import { randomUUID } from 'node:crypto';
import { TextDecoder } from 'node:util';
import * as vscode from 'vscode';
import type { TextChange } from './core/changes';
import {
  computeLineChanges,
  resolveDocumentState,
  splitSourceTextLines,
  type DocumentState,
} from './core/document-state';
import {
  applyDraftChanges,
  clearAllInDraft,
  clearRangeInDraft,
  createMarkDraftWithChanges,
  markRangeInDraft,
} from './core/draft';
import type { MarkDraft } from './core/draft';
import { applyMarkState, clearMarksInRange, validateMarksAgainstLines } from './core/marks';
import { mergeMarksOnSave } from './core/save-merge';
import {
  isMarksStoragePath,
  isPathAtOrUnder,
  mapRelativePathUnderRename,
  shouldPruneStaleMarks,
} from './core/source-cleanup';
import { selectionToLineRange } from './core/selection';
import { MARKS_FILE_RELATIVE_PATH } from './core/types';
import type { MarkState } from './core/types';
import { isFileNotFound, workspaceRelativePath } from './paths';
import type { MarkStore } from './store';

const REVIEWED_COLOR_DEFAULT = 'rgba(46, 160, 67, 0.18)';
const QUESTION_COLOR_DEFAULT = 'rgba(210, 153, 34, 0.22)';
const SAVE_ATTEMPT_TIMEOUT_MILLISECONDS = 5_000;
const CLEAN_VALIDATION_DELAY_MILLISECONDS = 50;
const CLOSED_DRAFT_RETENTION_MILLISECONDS = 10_000;
const COMMIT_RETRY_DELAYS_MILLISECONDS = [2_000, 5_000, 15_000] as const;
const DELETED_SOURCE_SETTLE_MILLISECONDS = 150;

export interface ReviewMarkerControllerOptions {
  extensionUri: vscode.Uri;
  store: MarkStore;
  output: vscode.OutputChannel;
}

interface DocumentTarget {
  folder: vscode.WorkspaceFolder;
  relativePath: string;
}

interface FolderWatcher {
  marksWatcher: vscode.FileSystemWatcher;
  sourceWatcher: vscode.FileSystemWatcher;
  subscriptions: vscode.Disposable[];
}

interface PendingCommitEntry {
  key: string;
  target: DocumentTarget;
  draft: MarkDraft;
  savedLines: readonly string[];
  retryCount: number;
  retryTimer?: ReturnType<typeof setTimeout>;
  retryInFlight?: boolean;
}

interface ClosedDraftEntry {
  draft: MarkDraft;
  expiresTimer: ReturnType<typeof setTimeout>;
}

export class ReviewMarkerController implements vscode.Disposable {
  private readonly store: MarkStore;
  private readonly output: vscode.OutputChannel;
  private readonly extensionUri: vscode.Uri;
  private readonly disposables: vscode.Disposable[] = [];
  private readonly drafts = new Map<string, MarkDraft>();
  private readonly folderWatchers = new Map<string, FolderWatcher>();
  private readonly documentStates = new Map<string, DocumentState>();
  private readonly pendingSaveAttempts = new Map<string, ReturnType<typeof setTimeout>>();
  private readonly committingDraftKeys = new Set<string>();
  private readonly cleanValidationTimers = new Map<string, ReturnType<typeof setTimeout>>();
  private readonly pendingCommitDrafts = new Map<string, PendingCommitEntry>();
  private readonly recentlyClosedDrafts = new Map<string, ClosedDraftEntry>();
  private readonly pendingDeleteTimers = new Set<ReturnType<typeof setTimeout>>();
  private reviewedDecoration!: vscode.TextEditorDecorationType;
  private questionDecoration!: vscode.TextEditorDecorationType;
  private disposed = false;

  constructor(options: ReviewMarkerControllerOptions) {
    this.store = options.store;
    this.output = options.output;
    this.extensionUri = options.extensionUri;
    this.recreateDecorationTypes();
    this.registerListeners();
  }

  async initialize(): Promise<void> {
    for (const folder of vscode.workspace.workspaceFolders ?? []) {
      this.ensureFolderWatcher(folder);
      await this.cleanMissingTrackedSources(folder);
    }
    for (const document of vscode.workspace.textDocuments) {
      await this.reconcileDocumentState(document);
      this.scheduleCleanValidation(document);
    }
    this.renderVisibleEditors();
  }

  async markState(state: MarkState): Promise<void> {
    const editor = vscode.window.activeTextEditor;
    if (!editor) {
      void vscode.window.showWarningMessage('Human Review Marker: Open a text file first.');
      return;
    }
    const document = editor.document;
    const target = this.resolveDocument(document);
    if (!target) {
      void vscode.window.showWarningMessage(
        'Human Review Marker: Review marks can only be saved for files inside an open workspace folder on the local file system.',
      );
      return;
    }
    const initialRange = selectionToLineRange(editor.selection);
    if (!initialRange) {
      void vscode.window.showWarningMessage('Human Review Marker: Select one or more lines first.');
      return;
    }

    await this.store.ensureFolderLoaded(target.folder);
    if (await this.isDocumentInCleanState(document)) {
      const selection = this.readCurrentSelection(editor);
      if (!selection) {
        return;
      }
      const key = document.uri.toString();
      this.drafts.delete(key);
      const pendingCommit = this.pendingCommitDrafts.get(key);
      const status = await this.store.updateFileMarks(target.folder, target.relativePath, (current) => {
        const baseMarks = pendingCommit
          ? mergeMarksOnSave(current, pendingCommit.draft, selection.lines)
          : current;
        return applyMarkState(
          baseMarks,
          selection.lines,
          selection.startLine,
          selection.endLine,
          state,
          {
            now: new Date().toISOString(),
            newId: () => randomUUID(),
          },
        );
      });
      if (status !== 'failed') {
        if (pendingCommit) {
          this.removePendingCommit(key);
        }
        this.renderVisibleEditors();
      }
      return;
    }
    const key = document.uri.toString();
    const draft = await this.ensureDraftForDirtyDocument(document, target);
    if (!draft) {
      this.output.appendLine(`[review] Unable to prepare a mark draft for ${target.relativePath}.`);
      return;
    }
    const selection = this.readCurrentSelection(editor);
    if (!selection) {
      return;
    }
    this.drafts.set(
      key,
      markRangeInDraft(
        draft,
        selection.lines,
        selection.startLine,
        selection.endLine,
        state,
        {
          now: new Date().toISOString(),
          newId: () => randomUUID(),
        },
      ),
    );
    this.renderVisibleEditors();
  }

  async clearSelectionMarks(): Promise<void> {
    const editor = vscode.window.activeTextEditor;
    if (!editor) {
      void vscode.window.showWarningMessage('Human Review Marker: Open a text file first.');
      return;
    }
    const document = editor.document;
    const target = this.resolveDocument(document);
    if (!target) {
      void vscode.window.showWarningMessage(
        'Human Review Marker: Review marks can only be saved for files inside an open workspace folder on the local file system.',
      );
      return;
    }
    const initialRange = selectionToLineRange(editor.selection);
    if (!initialRange) {
      void vscode.window.showWarningMessage('Human Review Marker: Select one or more lines first.');
      return;
    }

    await this.store.ensureFolderLoaded(target.folder);
    if (await this.isDocumentInCleanState(document)) {
      const selection = this.readCurrentSelection(editor);
      if (!selection) {
        return;
      }
      const key = document.uri.toString();
      this.drafts.delete(key);
      const pendingCommit = this.pendingCommitDrafts.get(key);
      const status = await this.store.updateFileMarks(target.folder, target.relativePath, (current) => {
        const baseMarks = pendingCommit
          ? mergeMarksOnSave(current, pendingCommit.draft, selection.lines)
          : current;
        return clearMarksInRange(
          baseMarks,
          selection.lines,
          selection.startLine,
          selection.endLine,
          () => randomUUID(),
        );
      });
      if (status !== 'failed') {
        if (pendingCommit) {
          this.removePendingCommit(key);
        }
        this.renderVisibleEditors();
      }
      return;
    }
    const key = document.uri.toString();
    const draft = await this.ensureDraftForDirtyDocument(document, target);
    if (!draft) {
      this.output.appendLine(`[review] Unable to prepare a mark draft for ${target.relativePath}.`);
      return;
    }
    const selection = this.readCurrentSelection(editor);
    if (!selection) {
      return;
    }
    this.drafts.set(
      key,
      clearRangeInDraft(
        draft,
        selection.lines,
        selection.startLine,
        selection.endLine,
        () => randomUUID(),
      ),
    );
    this.renderVisibleEditors();
  }

  async clearFileMarks(): Promise<void> {
    const editor = vscode.window.activeTextEditor;
    if (!editor) {
      void vscode.window.showWarningMessage('Human Review Marker: Open a text file first.');
      return;
    }
    const document = editor.document;
    const target = this.resolveDocument(document);
    if (!target) {
      void vscode.window.showWarningMessage(
        'Human Review Marker: Review marks can only be saved for files inside an open workspace folder on the local file system.',
      );
      return;
    }
    await this.store.ensureFolderLoaded(target.folder);
    if (await this.isDocumentInCleanState(document)) {
      const key = document.uri.toString();
      this.drafts.delete(key);
      const pendingCommit = this.pendingCommitDrafts.get(key);
      const status = await this.store.updateFileMarks(target.folder, target.relativePath, () => []);
      if (status !== 'failed') {
        if (pendingCommit) {
          this.removePendingCommit(key);
        }
        this.renderVisibleEditors();
      }
      return;
    }
    const key = document.uri.toString();
    const draft = await this.ensureDraftForDirtyDocument(document, target);
    if (!draft) {
      this.output.appendLine(`[review] Unable to prepare a mark draft for ${target.relativePath}.`);
      return;
    }
    this.drafts.set(key, clearAllInDraft(draft));
    this.renderVisibleEditors();
  }

  dispose(): void {
    if (this.disposed) {
      return;
    }
    this.disposed = true;
    this.drafts.clear();
    this.documentStates.clear();
    this.committingDraftKeys.clear();
    for (const timer of this.pendingSaveAttempts.values()) {
      clearTimeout(timer);
    }
    this.pendingSaveAttempts.clear();
    for (const timer of this.cleanValidationTimers.values()) {
      clearTimeout(timer);
    }
    this.cleanValidationTimers.clear();
    for (const entry of this.pendingCommitDrafts.values()) {
      if (entry.retryTimer) {
        clearTimeout(entry.retryTimer);
        entry.retryTimer = undefined;
      }
    }
    this.pendingCommitDrafts.clear();
    for (const entry of this.recentlyClosedDrafts.values()) {
      clearTimeout(entry.expiresTimer);
    }
    this.recentlyClosedDrafts.clear();
    for (const timer of this.pendingDeleteTimers) {
      clearTimeout(timer);
    }
    this.pendingDeleteTimers.clear();
    for (const watcherEntry of this.folderWatchers.values()) {
      watcherEntry.marksWatcher.dispose();
      watcherEntry.sourceWatcher.dispose();
      for (const subscription of watcherEntry.subscriptions) {
        subscription.dispose();
      }
    }
    this.folderWatchers.clear();
    for (const disposable of this.disposables) {
      disposable.dispose();
    }
    this.disposables.length = 0;
    this.reviewedDecoration.dispose();
    this.questionDecoration.dispose();
  }

  private registerListeners(): void {
    this.disposables.push(
      vscode.window.onDidChangeActiveTextEditor(() => this.renderVisibleEditors()),
      vscode.window.onDidChangeVisibleTextEditors(() => this.renderVisibleEditors()),
      vscode.window.onDidChangeWindowState((state) => {
        if (!state.focused) {
          return;
        }
        void this.runSafely('focus refresh', async () => {
          const folders = vscode.workspace.workspaceFolders ?? [];
          for (const folder of folders) {
            await this.store.reloadFolder(folder);
            await this.cleanMissingTrackedSources(folder);
            for (const relativePath of this.store.getTrackedFilePaths(folder)) {
              const uri = vscode.Uri.joinPath(folder.uri, ...relativePath.split('/'));
              await this.pruneStaleMarksForSource(folder, relativePath, uri);
            }
          }
          this.triggerPendingCommitRetriesNow();
          this.renderVisibleEditors();
        });
      }),
      vscode.workspace.onDidChangeConfiguration((event) => {
        if (!event.affectsConfiguration('reviewMarker')) {
          return;
        }
        this.recreateDecorationTypes();
        this.renderVisibleEditors();
      }),
      vscode.workspace.onDidOpenTextDocument((document) => {
        void this.runSafely('open check', async () => {
          await this.reconcileDocumentState(document);
          this.scheduleCleanValidation(document);
          this.renderVisibleEditors();
        });
      }),
      vscode.workspace.onDidCloseTextDocument((document) => {
        const documentKey = document.uri.toString();
        const draft = this.drafts.get(documentKey);
        if (draft) {
          this.drafts.delete(documentKey);
          this.stashRecentlyClosedDraft(documentKey, draft);
        }
        this.documentStates.delete(documentKey);
        this.clearPendingSaveAttempt(documentKey);
        this.clearCleanValidationTimer(documentKey);
      }),
      vscode.workspace.onDidChangeTextDocument((event) => this.handleDocumentChanged(event)),
      vscode.workspace.onWillSaveTextDocument((event) => {
        this.beginPendingSaveAttempt(event.document);
      }),
      vscode.workspace.onDidSaveTextDocument((document) => {
        const key = document.uri.toString();
        // Register the commit before clearing the save attempt so at least one
        // of the two flags stays set throughout the handoff.
        this.committingDraftKeys.add(key);
        this.clearPendingSaveAttempt(key);
        this.clearCleanValidationTimer(key);
        const draftToCommit = this.drafts.get(key);

        void this.runSafely('save commit', async () => {
          try {
            await this.commitDraftOnSave(document, draftToCommit);
          } finally {
            try {
              await this.reconcileDocumentState(document);
            } finally {
              this.committingDraftKeys.delete(key);
              this.scheduleCleanValidation(document);
              this.renderVisibleEditors();
            }
          }
        });
      }),
      vscode.workspace.onDidRenameFiles((event) => {
        // Migrate drafts synchronously before any async store transaction so
        // later change/close events observe consistent state.
        this.migrateStateForRenamedFiles(event.files);
        void this.runSafely('rename files', async () => {
          await this.store.renameFiles(event.files);
          for (const document of vscode.workspace.textDocuments) {
            if (!this.isDocumentUnderRenamedTargets(document, event.files)) {
              continue;
            }
            await this.reconcileDocumentState(document);
            this.scheduleCleanValidation(document);
          }
          this.renderVisibleEditors();
        });
      }),
      vscode.workspace.onDidDeleteFiles((event) => {
        void this.runSafely('delete files', async () => {
          await this.store.deleteUris(event.files);
          this.renderVisibleEditors();
        });
      }),
      vscode.workspace.onDidChangeWorkspaceFolders((event) => {
        void this.runSafely('workspace folder change', () => this.handleWorkspaceFoldersChanged(event));
      }),
    );
  }

  private async handleWorkspaceFoldersChanged(event: vscode.WorkspaceFoldersChangeEvent): Promise<void> {
    for (const folder of event.removed) {
      this.removeFolderWatcher(folder);
    }
    this.store.removeFolders(event.removed);
    for (const folder of event.added) {
      await this.store.ensureFolderLoaded(folder);
      this.ensureFolderWatcher(folder);
      await this.cleanMissingTrackedSources(folder);
    }
    for (const document of vscode.workspace.textDocuments) {
      await this.reconcileDocumentState(document);
      this.scheduleCleanValidation(document);
    }
    this.renderVisibleEditors();
  }

  private stashRecentlyClosedDraft(key: string, draft: MarkDraft): void {
    const existing = this.recentlyClosedDrafts.get(key);
    if (existing) {
      clearTimeout(existing.expiresTimer);
    }
    const expiresTimer = setTimeout(() => {
      this.recentlyClosedDrafts.delete(key);
    }, CLOSED_DRAFT_RETENTION_MILLISECONDS);
    expiresTimer.unref?.();
    this.recentlyClosedDrafts.set(key, { draft, expiresTimer });
  }

  private isDocumentUnderRenamedTargets(
    document: vscode.TextDocument,
    files: readonly { oldUri: vscode.Uri; newUri: vscode.Uri }[],
  ): boolean {
    const target = this.resolveDocument(document);
    if (!target) {
      return false;
    }
    return files.some(({ newUri }) => {
      const newFolder = vscode.workspace.getWorkspaceFolder(newUri);
      if (!newFolder || newFolder.uri.toString() !== target.folder.uri.toString()) {
        return false;
      }
      const newBaseRelative = workspaceRelativePath(newFolder, newUri);
      return newBaseRelative !== undefined && isPathAtOrUnder(target.relativePath, newBaseRelative);
    });
  }

  private resolveRenamedLocation(
    candidateUri: vscode.Uri,
    files: readonly { oldUri: vscode.Uri; newUri: vscode.Uri }[],
  ): { newUri: vscode.Uri; target: DocumentTarget } | undefined {
    const candidateFolder = vscode.workspace.getWorkspaceFolder(candidateUri);
    const candidateRelative = candidateFolder
      ? workspaceRelativePath(candidateFolder, candidateUri)
      : undefined;
    if (!candidateFolder || candidateRelative === undefined) {
      return undefined;
    }
    for (const { oldUri, newUri } of files) {
      const oldFolder = vscode.workspace.getWorkspaceFolder(oldUri);
      const newFolder = vscode.workspace.getWorkspaceFolder(newUri);
      const oldRelative = oldFolder ? workspaceRelativePath(oldFolder, oldUri) : undefined;
      const newRelative = newFolder ? workspaceRelativePath(newFolder, newUri) : undefined;
      if (
        !oldFolder ||
        !newFolder ||
        oldRelative === undefined ||
        newRelative === undefined
      ) {
        continue;
      }
      const mappedRelative = mapRelativePathUnderRename(
        candidateRelative,
        oldRelative,
        newRelative,
      );
      if (mappedRelative === undefined) {
        continue;
      }
      const targetNewUri =
        candidateRelative === oldRelative
          ? newUri
          : vscode.Uri.joinPath(newFolder.uri, ...mappedRelative.split('/'));
      const resolvedNewFolder = vscode.workspace.getWorkspaceFolder(targetNewUri) ?? newFolder;
      const resolvedNewRelative = workspaceRelativePath(resolvedNewFolder, targetNewUri);
      if (resolvedNewRelative === undefined) {
        continue;
      }
      return {
        newUri: targetNewUri,
        target: { folder: resolvedNewFolder, relativePath: resolvedNewRelative },
      };
    }
    return undefined;
  }

  private migrateStateForRenamedFiles(
    files: readonly { oldUri: vscode.Uri; newUri: vscode.Uri }[],
  ): void {
    if (files.length === 0) {
      return;
    }
    const migratedTargetKeys = new Set<string>();

    for (const oldKey of [...this.drafts.keys()]) {
      const renamed = this.resolveRenamedLocation(vscode.Uri.parse(oldKey), files);
      if (!renamed) {
        continue;
      }
      const sourceDraft = this.drafts.get(oldKey);
      if (!sourceDraft) {
        continue;
      }
      const newKey = renamed.newUri.toString();
      if (oldKey !== newKey) {
        this.drafts.delete(oldKey);
      }
      this.drafts.set(newKey, sourceDraft);
      migratedTargetKeys.add(newKey);
    }

    for (const closedKey of [...this.recentlyClosedDrafts.keys()]) {
      const renamed = this.resolveRenamedLocation(vscode.Uri.parse(closedKey), files);
      if (!renamed) {
        continue;
      }
      const closedEntry = this.recentlyClosedDrafts.get(closedKey);
      if (!closedEntry) {
        continue;
      }
      clearTimeout(closedEntry.expiresTimer);
      this.recentlyClosedDrafts.delete(closedKey);
      const newKey = renamed.newUri.toString();
      const hasOpenDirtyTarget = vscode.workspace.textDocuments.some(
        (document) => document.uri.toString() === newKey && document.isDirty,
      );
      if (hasOpenDirtyTarget && !migratedTargetKeys.has(newKey)) {
        this.drafts.set(newKey, closedEntry.draft);
        migratedTargetKeys.add(newKey);
      }
    }

    for (const newKey of [...this.drafts.keys()]) {
      if (migratedTargetKeys.has(newKey)) {
        continue;
      }
      const document = vscode.workspace.textDocuments.find(
        (candidate) => candidate.uri.toString() === newKey,
      );
      if (document && this.isDocumentUnderRenamedTargets(document, files)) {
        this.drafts.delete(newKey);
      }
    }

    for (const oldKey of [...this.pendingSaveAttempts.keys()]) {
      const renamed = this.resolveRenamedLocation(vscode.Uri.parse(oldKey), files);
      if (!renamed) {
        continue;
      }
      const newKey = renamed.newUri.toString();
      this.clearPendingSaveAttempt(oldKey);
      const newDocument = vscode.workspace.textDocuments.find(
        (document) => document.uri.toString() === newKey,
      );
      if (newDocument) {
        this.beginPendingSaveAttempt(newDocument);
      }
    }

    for (const oldKey of [...this.documentStates.keys()]) {
      const renamed = this.resolveRenamedLocation(vscode.Uri.parse(oldKey), files);
      if (!renamed) {
        continue;
      }
      const newKey = renamed.newUri.toString();
      const state = this.documentStates.get(oldKey);
      if (!state) {
        continue;
      }
      if (oldKey !== newKey) {
        this.documentStates.delete(oldKey);
      }
      this.documentStates.set(newKey, state);
    }

    for (const oldKey of [...this.pendingCommitDrafts.keys()]) {
      const renamed = this.resolveRenamedLocation(vscode.Uri.parse(oldKey), files);
      if (!renamed) {
        continue;
      }
      const newKey = renamed.newUri.toString();
      const entry = this.pendingCommitDrafts.get(oldKey);
      if (!entry) {
        continue;
      }
      if (oldKey !== newKey) {
        this.pendingCommitDrafts.delete(oldKey);
      }
      const existingNewEntry = this.pendingCommitDrafts.get(newKey);
      if (existingNewEntry && existingNewEntry !== entry) {
        this.removePendingCommitByEntry(existingNewEntry);
      }
      entry.key = newKey;
      entry.target = renamed.target;
      this.pendingCommitDrafts.set(newKey, entry);
    }
  }

  private ensureFolderWatcher(folder: vscode.WorkspaceFolder): void {
    const key = folder.uri.toString();
    if (this.folderWatchers.has(key)) {
      return;
    }
    const marksWatcher = vscode.workspace.createFileSystemWatcher(
      new vscode.RelativePattern(folder, MARKS_FILE_RELATIVE_PATH),
    );
    const reloadMarks = () => {
      void this.runSafely('external marks change', async () => {
        const changed = await this.store.reloadFolder(folder);
        if (changed) {
          this.triggerPendingCommitRetriesNow();
        }
        this.renderVisibleEditors();
      });
    };
    const sourceWatcher = vscode.workspace.createFileSystemWatcher(
      new vscode.RelativePattern(folder, '**/*'),
    );
    const handleSourceChange = (uri: vscode.Uri) => {
      void this.runSafely('external source change', async () => {
        const relativePath = workspaceRelativePath(folder, uri);
        if (!relativePath || isMarksStoragePath(relativePath)) {
          return;
        }
        if (this.store.getMarks(folder, relativePath).length === 0) {
          return;
        }
        await this.pruneStaleMarksForSource(folder, relativePath, uri);
        this.renderVisibleEditors();
      });
    };
    const handleSourceDelete = (uri: vscode.Uri) => {
      const relativePath = workspaceRelativePath(folder, uri);
      if (!relativePath || isMarksStoragePath(relativePath)) {
        return;
      }
      // File operations such as IDE renames also delete the old path; waiting
      // briefly lets an IDE rename transaction move the entries first.
      const timer = setTimeout(() => {
        this.pendingDeleteTimers.delete(timer);
        void this.runSafely('external source delete', async () => {
          await this.cleanMarksForDeletedSource(folder, relativePath, uri);
          this.renderVisibleEditors();
        });
      }, DELETED_SOURCE_SETTLE_MILLISECONDS);
      timer.unref?.();
      this.pendingDeleteTimers.add(timer);
    };
    const subscriptions = [
      marksWatcher.onDidCreate(reloadMarks),
      marksWatcher.onDidChange(reloadMarks),
      marksWatcher.onDidDelete(reloadMarks),
      sourceWatcher.onDidChange(handleSourceChange),
      sourceWatcher.onDidDelete(handleSourceDelete),
    ];
    this.folderWatchers.set(key, { marksWatcher, sourceWatcher, subscriptions });
  }

  private removeFolderWatcher(folder: vscode.WorkspaceFolder): void {
    const key = folder.uri.toString();
    const watcherEntry = this.folderWatchers.get(key);
    if (!watcherEntry) {
      return;
    }
    this.folderWatchers.delete(key);
    watcherEntry.marksWatcher.dispose();
    watcherEntry.sourceWatcher.dispose();
    for (const subscription of watcherEntry.subscriptions) {
      subscription.dispose();
    }
  }

  private async pruneStaleMarksForSource(
    folder: vscode.WorkspaceFolder,
    relativePath: string,
    uri: vscode.Uri,
  ): Promise<void> {
    if (isMarksStoragePath(relativePath)) {
      return;
    }
    const documentKey = uri.toString();
    if (this.hasPendingDraftState(documentKey)) {
      return;
    }
    if (this.store.getMarks(folder, relativePath).length === 0) {
      return;
    }
    const sourceText = await this.readTextFromUri(uri);
    if (sourceText === undefined) {
      return;
    }
    // A save may have started while the source file was being read; the save
    // commit owns validation of the freshly saved source lines.
    if (this.hasPendingDraftState(documentKey)) {
      return;
    }
    const document = vscode.workspace.textDocuments.find(
      (candidate) => candidate.uri.toString() === documentKey,
    );
    const shouldPrune = shouldPruneStaleMarks({
      relativePath,
      hasMarks: true,
      document: document
        ? { isDirty: document.isDirty, bufferText: document.getText(), sourceText }
        : undefined,
    });
    if (!shouldPrune) {
      return;
    }
    const sourceLines = splitSourceTextLines(sourceText);
    let removedCount = 0;
    const status = await this.store.updateFileMarks(folder, relativePath, (current) => {
      if (this.hasPendingDraftState(documentKey)) {
        removedCount = 0;
        return current;
      }
      const valid = validateMarksAgainstLines(current, sourceLines);
      removedCount = current.length - valid.length;
      return valid;
    });
    if (status === 'written' && removedCount > 0) {
      this.output.appendLine(
        `[review] Removed ${removedCount} mark(s) from ${relativePath} because the source file changed.`,
      );
    }
  }

  private async cleanMarksForDeletedSource(
    folder: vscode.WorkspaceFolder,
    relativePath: string,
    uri: vscode.Uri,
  ): Promise<void> {
    if (isMarksStoragePath(relativePath)) {
      return;
    }
    const uriKey = uri.toString();
    if (this.committingDraftKeys.has(uriKey) || this.pendingSaveAttempts.has(uriKey)) {
      return;
    }
    if (await this.sourceUriExists(uri)) {
      return;
    }
    const result = await this.store.deleteFileMarksForPaths(folder, [relativePath]);
    if (result.status === 'written' && result.removedMarks > 0) {
      this.output.appendLine(
        `[review] Removed ${result.removedMarks} mark(s) for ${relativePath} because the source file was deleted.`,
      );
    }
  }

  private async cleanMissingTrackedSources(folder: vscode.WorkspaceFolder): Promise<void> {
    const missingPaths: string[] = [];
    for (const relativePath of this.store.getTrackedFilePaths(folder)) {
      if (isMarksStoragePath(relativePath)) {
        continue;
      }
      const uri = vscode.Uri.joinPath(folder.uri, ...relativePath.split('/'));
      const uriKey = uri.toString();
      if (this.committingDraftKeys.has(uriKey) || this.pendingSaveAttempts.has(uriKey)) {
        continue;
      }
      if (!(await this.sourceUriExists(uri))) {
        missingPaths.push(relativePath);
      }
    }
    if (missingPaths.length === 0) {
      return;
    }
    const result = await this.store.deleteFileMarksForPaths(folder, missingPaths);
    if (result.status === 'written' && result.removedMarks > 0) {
      this.output.appendLine(
        `[review] Removed ${result.removedMarks} mark(s) for ${missingPaths.length} missing source file(s).`,
      );
    }
  }

  private async sourceUriExists(uri: vscode.Uri): Promise<boolean> {
    try {
      const stat = await vscode.workspace.fs.stat(uri);
      return (stat.type & vscode.FileType.Directory) === 0;
    } catch (error) {
      if (isFileNotFound(error)) {
        return false;
      }
      this.logError('check source file', error);
      return true;
    }
  }

  private handleDocumentChanged(event: vscode.TextDocumentChangeEvent): void {
    const document = event.document;
    const target = this.resolveDocument(document);
    if (!target) {
      return;
    }

    const key = document.uri.toString();
    const isUndoOrRedo =
      event.reason === vscode.TextDocumentChangeReason.Undo ||
      event.reason === vscode.TextDocumentChangeReason.Redo;
    const isContentResetWithoutDirtyFlag =
      event.contentChanges.length > 0 && !document.isDirty;
    if (isUndoOrRedo || isContentResetWithoutDirtyFlag) {
      // Undo/Redo or content resets such as Revert/Discard are not the normal
      // save dirty-flag event, whose contentChanges array is empty.
      this.clearPendingSaveAttempt(key);
    }

    if (event.contentChanges.length > 0) {
      // Snapshot the changed document synchronously with the event so later
      // async work never pairs these changes with a newer document state.
      const linesAfter = getDocumentLines(document);
      const changes: TextChange[] = event.contentChanges.map((change) => ({
        startLine: change.range.start.line,
        startCharacter: change.range.start.character,
        endLine: change.range.end.line,
        endCharacter: change.range.end.character,
        text: change.text,
      }));
      if (this.store.isFolderLoaded(target.folder)) {
        this.applyDocumentChangeToDraft(document, target, changes, linesAfter);
        this.renderVisibleEditors();
      } else {
        void this.runSafely('document change', async () => {
          await this.store.ensureFolderLoaded(target.folder);
          this.applyDocumentChangeToDraft(document, target, changes, linesAfter);
          this.renderVisibleEditors();
        });
      }
    }
    // Dirty flags and content changes can be delivered in separate events in
    // either order, so every change event reconciles against the source file.
    void this.runSafely('document state check', async () => {
      await this.reconcileDocumentState(document);
      this.scheduleCleanValidation(document);
      this.renderVisibleEditors();
    });
  }

  private applyDocumentChangeToDraft(
    document: vscode.TextDocument,
    target: DocumentTarget,
    changes: readonly TextChange[],
    linesAfter: readonly string[],
  ): void {
    const key = document.uri.toString();
    const existing = this.drafts.get(key);
    if (existing) {
      this.drafts.set(key, applyDraftChanges(existing, changes, linesAfter));
      return;
    }
    const pendingCommit = this.pendingCommitDrafts.get(key);
    if (pendingCommit) {
      this.drafts.set(key, applyDraftChanges(pendingCommit.draft, changes, linesAfter));
    } else {
      const baseline = this.store.getMarks(target.folder, target.relativePath);
      this.drafts.set(key, createMarkDraftWithChanges(baseline, changes, linesAfter));
    }
  }

  private beginPendingSaveAttempt(document: vscode.TextDocument): void {
    const key = document.uri.toString();
    this.clearPendingSaveAttempt(key);
    const timer = setTimeout(() => {
      this.pendingSaveAttempts.delete(key);
      void this.runSafely('save attempt timeout settle', () =>
        this.settleTimedOutSaveAttempt(document),
      );
    }, SAVE_ATTEMPT_TIMEOUT_MILLISECONDS);
    timer.unref?.();
    this.pendingSaveAttempts.set(key, timer);
  }

  private async settleTimedOutSaveAttempt(document: vscode.TextDocument): Promise<void> {
    const key = document.uri.toString();
    const draft = this.drafts.get(key);
    const target = this.resolveDocument(document);
    if (!document.isDirty && draft && target) {
      // The dirty flag cleared but onDidSave never arrived: the source file is
      // already saved, so hand the draft over for an immediate retry instead
      // of discarding it.
      const sourceText = await this.readSourceFileText(document);
      if (
        !this.disposed &&
        sourceText !== undefined &&
        !document.isDirty &&
        document.getText() === sourceText &&
        this.drafts.get(key) === draft
      ) {
        this.enqueuePendingCommit(key, target, draft, splitSourceTextLines(sourceText), 0);
        this.drafts.delete(key);
        this.documentStates.set(key, 'clean');
        this.renderVisibleEditors();
        return;
      }
    }
    // The document is still dirty (for example a failed conflicting save whose
    // prompt is unresolved); keep the draft and keep pruning frozen.
    await this.reconcileDocumentState(document);
    this.scheduleCleanValidation(document);
    this.renderVisibleEditors();
  }

  private clearPendingSaveAttempt(key: string): void {
    const timer = this.pendingSaveAttempts.get(key);
    if (timer) {
      clearTimeout(timer);
      this.pendingSaveAttempts.delete(key);
    }
  }

  /** True while a live draft or unsettled save/commit must prevent in-place store pruning. */
  private hasPendingDraftState(key: string): boolean {
    return (
      this.drafts.has(key) ||
      this.committingDraftKeys.has(key) ||
      this.pendingSaveAttempts.has(key) ||
      this.pendingCommitDrafts.has(key)
    );
  }

  private async commitDraftOnSave(
    document: vscode.TextDocument,
    draftToCommit: MarkDraft | undefined,
  ): Promise<void> {
    const target = this.resolveDocument(document);
    if (!target || !draftToCommit) {
      return;
    }
    const key = document.uri.toString();
    await this.store.ensureFolderLoaded(target.folder);
    const sourceText = await this.readSourceFileText(document);
    if (sourceText === undefined) {
      this.settleDraftAfterCommitAttempt(document, draftToCommit);
      return;
    }
    if (resolveDocumentState(document.isDirty, document.getText(), sourceText) !== 'clean') {
      // The user kept typing during the save, so the document is still dirty;
      // skip this commit and keep the newer draft for the next save.
      return;
    }

    const savedLines = splitSourceTextLines(sourceText);
    const status = await this.store.updateFileMarks(target.folder, target.relativePath, (current) =>
      mergeMarksOnSave(current, draftToCommit, savedLines),
    );
    if (status === 'failed') {
      this.output.appendLine(
        `[review] Failed to commit mark draft for ${target.relativePath}; scheduling retry.`,
      );
      // Queue the retry (freezing store pruning) before settling the draft
      // reference and display state.
      this.enqueuePendingCommit(key, target, draftToCommit, savedLines);
      this.settleDraftAfterCommitAttempt(document, draftToCommit);
      return;
    }

    this.removePendingCommit(key);
    this.settleDraftAfterCommitAttempt(document, draftToCommit);
  }

  /**
   * Settles the draft reference and display state after a commit attempt
   * without clobbering newer edits made while the transaction was in flight.
   */
  private settleDraftAfterCommitAttempt(
    document: vscode.TextDocument,
    draftToCommit: MarkDraft,
  ): void {
    const key = document.uri.toString();
    if (document.isDirty) {
      this.documentStates.set(key, 'dirty');
      return;
    }
    if (this.drafts.get(key) === draftToCommit) {
      this.drafts.delete(key);
    }
    this.documentStates.set(key, 'clean');
  }

  private async reconcileDocumentState(document: vscode.TextDocument): Promise<void> {
    const target = this.resolveDocument(document);
    if (!target) {
      return;
    }
    const key = document.uri.toString();
    await this.store.ensureFolderLoaded(target.folder);

    if (document.isDirty) {
      this.documentStates.set(key, 'dirty');
      if (!this.drafts.has(key)) {
        await this.createDraftForDirtyBuffer(document, target);
      }
      return;
    }

    const sourceText = await this.readSourceFileText(document);
    if (sourceText === undefined) {
      return;
    }
    const state = resolveDocumentState(document.isDirty, document.getText(), sourceText);
    this.documentStates.set(key, state);
    if (state === 'clean') {
      // Keep the draft only during an active save handoff or commit; display
      // selection is controlled separately by documentStates.
      if (!this.pendingSaveAttempts.has(key) && !this.committingDraftKeys.has(key)) {
        this.drafts.delete(key);
      }
      return;
    }
    if (!this.drafts.has(key)) {
      await this.createDraftForDirtyBuffer(document, target);
    }
  }

  private removePendingCommit(key: string): void {
    const entry = this.pendingCommitDrafts.get(key);
    if (entry) {
      this.removePendingCommitByEntry(entry);
    }
  }

  private removePendingCommitByEntry(entry: PendingCommitEntry): void {
    if (entry.retryTimer) {
      clearTimeout(entry.retryTimer);
      entry.retryTimer = undefined;
    }
    if (this.pendingCommitDrafts.get(entry.key) === entry) {
      this.pendingCommitDrafts.delete(entry.key);
    }
  }

  private enqueuePendingCommit(
    key: string,
    target: DocumentTarget,
    draft: MarkDraft,
    savedLines: readonly string[],
    initialDelayMs: number = COMMIT_RETRY_DELAYS_MILLISECONDS[0],
  ): void {
    this.removePendingCommit(key);
    const entry: PendingCommitEntry = {
      key,
      target,
      draft,
      savedLines,
      retryCount: 0,
      retryInFlight: false,
    };
    this.pendingCommitDrafts.set(key, entry);
    this.scheduleNextPendingCommitAttempt(entry, initialDelayMs);
  }

  private scheduleNextPendingCommitAttempt(entry: PendingCommitEntry, delayMs: number): void {
    if (entry.retryTimer) {
      clearTimeout(entry.retryTimer);
    }
    const timer = setTimeout(() => {
      entry.retryTimer = undefined;
      void this.runSafely('pending commit retry', () => this.runPendingCommitRetry(entry));
    }, delayMs);
    timer.unref?.();
    entry.retryTimer = timer;
  }

  private triggerPendingCommitRetriesNow(): void {
    for (const entry of [...this.pendingCommitDrafts.values()]) {
      if (!entry.retryInFlight) {
        this.scheduleNextPendingCommitAttempt(entry, 0);
      }
    }
  }

  private async runPendingCommitRetry(entry: PendingCommitEntry): Promise<void> {
    if (
      this.disposed ||
      entry.retryInFlight ||
      this.pendingCommitDrafts.get(entry.key) !== entry
    ) {
      return;
    }
    entry.retryInFlight = true;
    try {
      // Snapshot the target on each pass so a rename mid-flight can redirect
      // the retry to the new path without losing the entry.
      for (let targetPass = 0; targetPass < 3; targetPass += 1) {
        if (this.disposed || this.pendingCommitDrafts.get(entry.key) !== entry) {
          return;
        }
        const attemptTarget = entry.target;
        const sourceUri = vscode.Uri.joinPath(
          attemptTarget.folder.uri,
          ...attemptTarget.relativePath.split('/'),
        );
        const sourceText = await this.readTextFromUri(sourceUri);
        if (this.disposed || this.pendingCommitDrafts.get(entry.key) !== entry) {
          return;
        }
        if (entry.target !== attemptTarget) {
          // A rename migrated the entry while the old path was being read;
          // re-read the new target instead of dropping the entry.
          continue;
        }
        if (sourceText === undefined) {
          // The target is unchanged and its source file no longer exists;
          // orphaned marks are handled by the existing deletion cleanup.
          this.removePendingCommitByEntry(entry);
          return;
        }

        const latestSavedLines = splitSourceTextLines(sourceText);
        const status = await this.store.updateFileMarks(
          attemptTarget.folder,
          attemptTarget.relativePath,
          (current) => {
            // Re-check synchronously inside the transaction in case the entry
            // was replaced, removed, or migrated while the transaction queued.
            if (
              this.pendingCommitDrafts.get(entry.key) !== entry ||
              entry.target !== attemptTarget
            ) {
              return current;
            }
            return mergeMarksOnSave(current, entry.draft, latestSavedLines);
          },
        );
        if (this.disposed || this.pendingCommitDrafts.get(entry.key) !== entry) {
          return;
        }
        if (entry.target !== attemptTarget) {
          continue;
        }

        if (status === 'written' || status === 'unchanged') {
          this.removePendingCommitByEntry(entry);
          this.renderVisibleEditors();
          return;
        }

        entry.retryCount += 1;
        const nextDelay = COMMIT_RETRY_DELAYS_MILLISECONDS[entry.retryCount];
        if (nextDelay !== undefined) {
          this.scheduleNextPendingCommitAttempt(entry, nextDelay);
        } else {
          this.output.appendLine(
            `[review] Automatic retry pending until next focus or marks.json change for ${entry.target.relativePath}.`,
          );
        }
        return;
      }
      // The target changed during three consecutive read/write passes; fall
      // back to a normal delayed retry on the final path.
      if (!this.disposed && this.pendingCommitDrafts.get(entry.key) === entry) {
        this.scheduleNextPendingCommitAttempt(
          entry,
          COMMIT_RETRY_DELAYS_MILLISECONDS[entry.retryCount] ??
            COMMIT_RETRY_DELAYS_MILLISECONDS[0],
        );
      }
    } finally {
      entry.retryInFlight = false;
    }
  }

  private async isDocumentInCleanState(document: vscode.TextDocument): Promise<boolean> {
    if (document.isDirty) {
      return false;
    }
    const sourceText = await this.readSourceFileText(document);
    if (sourceText === undefined) {
      return false;
    }
    return resolveDocumentState(document.isDirty, document.getText(), sourceText) === 'clean';
  }

  private async readSourceFileText(document: vscode.TextDocument): Promise<string | undefined> {
    return this.readTextFromUri(document.uri);
  }

  private async readTextFromUri(uri: vscode.Uri): Promise<string | undefined> {
    try {
      const bytes = await vscode.workspace.fs.readFile(uri);
      return new TextDecoder('utf-8').decode(bytes);
    } catch (error) {
      if (!isFileNotFound(error)) {
        this.logError('read source file', error);
      }
      return undefined;
    }
  }

  private async ensureDraftForDirtyDocument(
    document: vscode.TextDocument,
    target: DocumentTarget,
  ): Promise<MarkDraft | undefined> {
    const key = document.uri.toString();
    const existing = this.drafts.get(key);
    if (existing) {
      return existing;
    }
    return this.createDraftForDirtyBuffer(document, target);
  }

  /**
   * Builds an initial draft for a document that is already dirty without
   * recorded change events by diffing the persisted source lines against the
   * current buffer lines and applying the diff to the persisted baseline marks.
   */
  private async createDraftForDirtyBuffer(
    document: vscode.TextDocument,
    target: DocumentTarget,
  ): Promise<MarkDraft | undefined> {
    const bufferLinesSnapshot = getDocumentLines(document);
    const bufferTextSnapshot = document.getText();
    const sourceText = await this.readSourceFileText(document);
    const key = document.uri.toString();
    if (
      sourceText === undefined ||
      this.disposed ||
      this.drafts.has(key) ||
      document.getText() !== bufferTextSnapshot
    ) {
      // The buffer changed or a draft appeared while reading the source file;
      // the newer change event already created or updated the draft.
      return this.drafts.get(key);
    }

    const sourceLines = splitSourceTextLines(sourceText);
    const pendingCommit = this.pendingCommitDrafts.get(key);
    const draft = pendingCommit
      ? applyDraftChanges(
          pendingCommit.draft,
          computeLineChanges(pendingCommit.savedLines, bufferLinesSnapshot),
          bufferLinesSnapshot,
        )
      : createMarkDraftWithChanges(
          this.store.getMarks(target.folder, target.relativePath),
          computeLineChanges(sourceLines, bufferLinesSnapshot),
          bufferLinesSnapshot,
        );
    if (resolveDocumentState(document.isDirty, document.getText(), sourceText) !== 'dirty') {
      return undefined;
    }
    this.drafts.set(key, draft);
    return draft;
  }

  private readCurrentSelection(
    editor: vscode.TextEditor,
  ): { lines: string[]; startLine: number; endLine: number } | undefined {
    const lines = getDocumentLines(editor.document);
    const range = selectionToLineRange(editor.selection);
    if (!range || range.startLine < 0 || range.endLine >= lines.length) {
      return undefined;
    }
    return { lines, startLine: range.startLine, endLine: range.endLine };
  }

  private scheduleCleanValidation(document: vscode.TextDocument): void {
    if (this.disposed) {
      return;
    }
    const key = document.uri.toString();
    this.clearCleanValidationTimer(key);
    const timer = setTimeout(() => {
      this.cleanValidationTimers.delete(key);
      void this.runSafely('clean mark validation', () => this.runCleanValidation(document));
    }, CLEAN_VALIDATION_DELAY_MILLISECONDS);
    timer.unref?.();
    this.cleanValidationTimers.set(key, timer);
  }

  private clearCleanValidationTimer(key: string): void {
    const timer = this.cleanValidationTimers.get(key);
    if (timer) {
      clearTimeout(timer);
      this.cleanValidationTimers.delete(key);
    }
  }

  private async runCleanValidation(document: vscode.TextDocument): Promise<void> {
    const target = this.resolveDocument(document);
    if (!target) {
      return;
    }
    const key = document.uri.toString();
    if (this.disposed || this.hasPendingDraftState(key)) {
      return;
    }
    const linesSnapshot = getDocumentLines(document);
    const bufferTextSnapshot = document.getText();
    await this.store.ensureFolderLoaded(target.folder);
    if (this.hasPendingDraftState(key) || !(await this.isDocumentInCleanState(document))) {
      return;
    }
    if (
      this.hasPendingDraftState(key) ||
      document.isDirty ||
      document.getText() !== bufferTextSnapshot
    ) {
      return;
    }
    let removedCount = 0;
    const status = await this.store.updateFileMarks(target.folder, target.relativePath, (current) => {
      // The transaction runs synchronously; re-check the document and all
      // draft/save/retry flags before removing any marks.
      if (
        this.hasPendingDraftState(key) ||
        document.isDirty ||
        document.getText() !== bufferTextSnapshot
      ) {
        removedCount = 0;
        return current;
      }
      const valid = validateMarksAgainstLines(current, linesSnapshot);
      removedCount = current.length - valid.length;
      return valid;
    });
    if (status === 'written' && removedCount > 0) {
      this.output.appendLine(
        `[review] Removed ${removedCount} mark(s) from ${target.relativePath} because marked content changed.`,
      );
    }
  }

  private resolveDocument(document: vscode.TextDocument): DocumentTarget | undefined {
    if (document.uri.scheme !== 'file') {
      return undefined;
    }
    const folder = vscode.workspace.getWorkspaceFolder(document.uri);
    if (!folder) {
      return undefined;
    }
    const relativePath = workspaceRelativePath(folder, document.uri);
    if (!relativePath || relativePath === MARKS_FILE_RELATIVE_PATH) {
      return undefined;
    }
    return { folder, relativePath };
  }

  private recreateDecorationTypes(): void {
    this.reviewedDecoration?.dispose();
    this.questionDecoration?.dispose();

    const config = vscode.workspace.getConfiguration('reviewMarker');
    const reviewedColor = readColor(config, 'reviewedColor', REVIEWED_COLOR_DEFAULT);
    const questionColor = readColor(config, 'questionColor', QUESTION_COLOR_DEFAULT);
    const showLineHighlights = config.get<boolean>('showLineHighlights', true);
    const showGutterIcons = config.get<boolean>('showGutterIcons', true);

    this.reviewedDecoration = vscode.window.createTextEditorDecorationType(
      buildDecorationOptions(
        reviewedColor,
        showLineHighlights,
        showGutterIcons,
        vscode.Uri.joinPath(this.extensionUri, 'media', 'check.svg'),
      ),
    );
    this.questionDecoration = vscode.window.createTextEditorDecorationType(
      buildDecorationOptions(
        questionColor,
        showLineHighlights,
        showGutterIcons,
        vscode.Uri.joinPath(this.extensionUri, 'media', 'question.svg'),
      ),
    );
  }

  private renderVisibleEditors(): void {
    if (this.disposed) {
      return;
    }
    for (const editor of vscode.window.visibleTextEditors) {
      this.applyDecorations(editor);
    }
  }

  private applyDecorations(editor: vscode.TextEditor): void {
    const document = editor.document;
    const target = this.resolveDocument(document);
    if (!target) {
      editor.setDecorations(this.reviewedDecoration, []);
      editor.setDecorations(this.questionDecoration, []);
      return;
    }

    // Clean documents display the persisted marks; dirty documents display the
    // in-memory mark draft for this editor process.
    const documentKey = document.uri.toString();
    const displayState =
      this.documentStates.get(documentKey) ?? (document.isDirty ? 'dirty' : 'clean');
    const draft = displayState === 'dirty' ? this.drafts.get(documentKey) : undefined;
    const storedMarks = draft ? draft.marks : this.store.getMarks(target.folder, target.relativePath);
    if (storedMarks.length === 0) {
      editor.setDecorations(this.reviewedDecoration, []);
      editor.setDecorations(this.questionDecoration, []);
      return;
    }

    // Render only marks whose recorded hash still matches the current buffer
    // lines, so stale data is never painted onto unrelated code.
    const marks = validateMarksAgainstLines(storedMarks, getDocumentLines(document));
    const reviewedOptions: vscode.DecorationOptions[] = [];
    const questionOptions: vscode.DecorationOptions[] = [];

    for (const mark of marks) {
      const lastLine = document.lineAt(mark.endLine);
      const range = new vscode.Range(mark.startLine, 0, mark.endLine, lastLine.text.length);
      const hoverMessage = new vscode.MarkdownString(
        mark.state === 'reviewed'
          ? '**Reviewed** — Human Review Marker'
          : '**Question** — Human Review Marker',
      );
      const option: vscode.DecorationOptions = { range, hoverMessage };
      if (mark.state === 'reviewed') {
        reviewedOptions.push(option);
      } else {
        questionOptions.push(option);
      }
    }

    editor.setDecorations(this.reviewedDecoration, reviewedOptions);
    editor.setDecorations(this.questionDecoration, questionOptions);
  }

  private async runSafely(action: string, operation: () => Promise<void>): Promise<void> {
    try {
      await operation();
    } catch (error) {
      this.logError(action, error);
    }
  }

  private logError(action: string, error: unknown): void {
    const message = error instanceof Error ? (error.stack ?? error.message) : String(error);
    this.output.appendLine(`[review] ${action} failed: ${message}`);
  }
}

function getDocumentLines(document: vscode.TextDocument): string[] {
  const lines = new Array<string>(document.lineCount);
  for (let index = 0; index < document.lineCount; index += 1) {
    lines[index] = document.lineAt(index).text;
  }
  return lines;
}

function readColor(config: vscode.WorkspaceConfiguration, key: string, fallback: string): string {
  const value = config.get<unknown>(key, fallback);
  return typeof value === 'string' && value.trim().length > 0 ? value.trim() : fallback;
}

function buildDecorationOptions(
  color: string,
  showLineHighlights: boolean,
  showGutterIcons: boolean,
  gutterIconPath: vscode.Uri,
): vscode.DecorationRenderOptions {
  const options: vscode.DecorationRenderOptions = {
    isWholeLine: true,
    overviewRulerColor: color,
    overviewRulerLane: vscode.OverviewRulerLane.Right,
  };
  if (showLineHighlights) {
    options.backgroundColor = color;
  }
  if (showGutterIcons) {
    options.gutterIconPath = gutterIconPath;
    options.gutterIconSize = 'contain';
  }
  return options;
}
