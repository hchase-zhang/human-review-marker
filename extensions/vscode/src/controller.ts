import { randomUUID } from 'node:crypto';
import { TextDecoder } from 'node:util';
import * as vscode from 'vscode';
import type { TextChange } from './core/changes';
import { computeLineChanges, resolveDocumentState, splitSourceTextLines } from './core/document-state';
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
import { isMarksStoragePath, shouldPruneStaleMarks } from './core/source-cleanup';
import { selectionToLineRange } from './core/selection';
import { MARKS_FILE_RELATIVE_PATH } from './core/types';
import type { MarkState } from './core/types';
import { isFileNotFound, workspaceRelativePath } from './paths';
import type { MarkStore } from './store';

const REVIEWED_COLOR_DEFAULT = 'rgba(46, 160, 67, 0.18)';
const QUESTION_COLOR_DEFAULT = 'rgba(210, 153, 34, 0.22)';
const PENDING_SAVE_TIMEOUT_MILLISECONDS = 5000;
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

export class ReviewMarkerController implements vscode.Disposable {
  private readonly store: MarkStore;
  private readonly output: vscode.OutputChannel;
  private readonly extensionUri: vscode.Uri;
  private readonly disposables: vscode.Disposable[] = [];
  private readonly drafts = new Map<string, MarkDraft>();
  private readonly folderWatchers = new Map<string, FolderWatcher>();
  private readonly pendingSaveDocuments = new Set<string>();
  private readonly pendingSaveTimers = new Map<string, ReturnType<typeof setTimeout>>();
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
      await this.validateDocument(document);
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
      this.drafts.delete(document.uri.toString());
      const status = await this.store.updateFileMarks(target.folder, target.relativePath, (current) =>
        applyMarkState(current, selection.lines, selection.startLine, selection.endLine, state, {
          now: new Date().toISOString(),
          newId: () => randomUUID(),
        }),
      );
      if (status !== 'failed') {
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
      this.drafts.delete(document.uri.toString());
      const status = await this.store.updateFileMarks(target.folder, target.relativePath, (current) =>
        clearMarksInRange(
          current,
          selection.lines,
          selection.startLine,
          selection.endLine,
          () => randomUUID(),
        ),
      );
      if (status !== 'failed') {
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
      this.drafts.delete(document.uri.toString());
      const status = await this.store.updateFileMarks(target.folder, target.relativePath, () => []);
      if (status !== 'failed') {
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
    for (const documentKey of [...this.pendingSaveDocuments]) {
      this.clearPendingSave(documentKey);
    }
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
          await this.validateDocument(document);
          this.renderVisibleEditors();
        });
      }),
      vscode.workspace.onDidCloseTextDocument((document) => {
        const documentKey = document.uri.toString();
        this.drafts.delete(documentKey);
        this.clearPendingSave(documentKey);
      }),
      vscode.workspace.onDidChangeTextDocument((event) => this.handleDocumentChanged(event)),
      vscode.workspace.onWillSaveTextDocument((event) => {
        this.markPendingSave(event.document.uri.toString());
      }),
      vscode.workspace.onDidSaveTextDocument((document) => {
        void this.runSafely('save commit', async () => {
          try {
            await this.commitDraftOnSave(document);
          } finally {
            this.clearPendingSave(document.uri.toString());
          }
          this.renderVisibleEditors();
        });
      }),
      vscode.workspace.onDidRenameFiles((event) => {
        void this.runSafely('rename files', async () => {
          await this.store.renameFiles(event.files);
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
      await this.validateDocument(document);
    }
    this.renderVisibleEditors();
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
        await this.store.reloadFolder(folder);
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
    if (this.pendingSaveDocuments.has(documentKey)) {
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
    if (this.pendingSaveDocuments.has(documentKey)) {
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
    if (this.pendingSaveDocuments.has(uri.toString())) {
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
      if (this.pendingSaveDocuments.has(uri.toString())) {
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
      await this.validateDocument(document);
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
    const baseline = this.store.getMarks(target.folder, target.relativePath);
    this.drafts.set(key, createMarkDraftWithChanges(baseline, changes, linesAfter));
  }

  private markPendingSave(documentKey: string): void {
    this.pendingSaveDocuments.add(documentKey);
    const existingTimer = this.pendingSaveTimers.get(documentKey);
    if (existingTimer) {
      clearTimeout(existingTimer);
    }
    const timer = setTimeout(() => {
      this.pendingSaveDocuments.delete(documentKey);
      this.pendingSaveTimers.delete(documentKey);
    }, PENDING_SAVE_TIMEOUT_MILLISECONDS);
    timer.unref?.();
    this.pendingSaveTimers.set(documentKey, timer);
  }

  private clearPendingSave(documentKey: string): void {
    this.pendingSaveDocuments.delete(documentKey);
    const timer = this.pendingSaveTimers.get(documentKey);
    if (timer) {
      clearTimeout(timer);
      this.pendingSaveTimers.delete(documentKey);
    }
  }

  private async commitDraftOnSave(document: vscode.TextDocument): Promise<void> {
    const target = this.resolveDocument(document);
    if (!target) {
      return;
    }
    const key = document.uri.toString();
    if (!this.drafts.has(key)) {
      return;
    }
    await this.store.ensureFolderLoaded(target.folder);
    const sourceText = await this.readSourceFileText(document);
    if (sourceText === undefined) {
      return;
    }
    if (resolveDocumentState(document.isDirty, document.getText(), sourceText) !== 'clean') {
      return;
    }
    const draft = this.drafts.get(key);
    if (!draft) {
      return;
    }
    const savedLines = splitSourceTextLines(sourceText);
    const status = await this.store.updateFileMarks(target.folder, target.relativePath, (current) =>
      mergeMarksOnSave(current, draft, savedLines),
    );
    if (status === 'failed') {
      this.output.appendLine(
        `[review] Failed to commit mark draft for ${target.relativePath}; keeping the draft.`,
      );
      return;
    }
    if (this.drafts.get(key) === draft) {
      this.drafts.delete(key);
    }
    await this.reconcileDocumentState(document);
  }

  private async reconcileDocumentState(document: vscode.TextDocument): Promise<void> {
    const target = this.resolveDocument(document);
    if (!target) {
      return;
    }
    const key = document.uri.toString();
    await this.store.ensureFolderLoaded(target.folder);
    if (document.isDirty) {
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
    if (state === 'clean') {
      if (!this.pendingSaveDocuments.has(key)) {
        this.drafts.delete(key);
      }
      return;
    }
    if (!this.drafts.has(key)) {
      await this.createDraftForDirtyBuffer(document, target);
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
    const changes = computeLineChanges(sourceLines, bufferLinesSnapshot);
    const baselineMarks = this.store.getMarks(target.folder, target.relativePath);
    const draft = createMarkDraftWithChanges(baselineMarks, changes, bufferLinesSnapshot);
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

  private async validateDocument(document: vscode.TextDocument): Promise<void> {
    const target = this.resolveDocument(document);
    if (!target) {
      return;
    }
    if (this.pendingSaveDocuments.has(document.uri.toString())) {
      return;
    }
    const lines = getDocumentLines(document);
    await this.store.ensureFolderLoaded(target.folder);
    if (!(await this.isDocumentInCleanState(document))) {
      return;
    }
    let removedCount = 0;
    const status = await this.store.updateFileMarks(target.folder, target.relativePath, (current) => {
      const valid = validateMarksAgainstLines(current, lines);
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
    const draft = this.drafts.get(document.uri.toString());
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
