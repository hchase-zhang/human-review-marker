import { randomUUID } from 'node:crypto';
import * as vscode from 'vscode';
import { applyTextChangesToMarks } from './core/changes';
import type { TextChange } from './core/changes';
import { applyMarkState, clearMarksInRange, validateMarksAgainstLines } from './core/marks';
import { selectionToLineRange } from './core/selection';
import { MARKS_FILE_RELATIVE_PATH } from './core/types';
import type { MarkState } from './core/types';
import { workspaceRelativePath } from './paths';
import type { MarkStore } from './store';

const REVIEWED_COLOR_DEFAULT = 'rgba(46, 160, 67, 0.18)';
const QUESTION_COLOR_DEFAULT = 'rgba(210, 153, 34, 0.22)';

export interface ReviewMarkerControllerOptions {
  extensionUri: vscode.Uri;
  store: MarkStore;
  output: vscode.OutputChannel;
}

interface DocumentTarget {
  folder: vscode.WorkspaceFolder;
  relativePath: string;
}

export class ReviewMarkerController implements vscode.Disposable {
  private readonly store: MarkStore;
  private readonly output: vscode.OutputChannel;
  private readonly extensionUri: vscode.Uri;
  private readonly disposables: vscode.Disposable[] = [];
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
    for (const document of vscode.workspace.textDocuments) {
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
    const range = selectionToLineRange(editor.selection);
    if (!range) {
      void vscode.window.showWarningMessage('Human Review Marker: Select one or more lines first.');
      return;
    }

    const lines = getDocumentLines(document);
    await this.store.ensureFolderLoaded(target.folder);
    const status = await this.store.updateFileMarks(target.folder, target.relativePath, (current) =>
      applyMarkState(current, lines, range.startLine, range.endLine, state, {
        now: new Date().toISOString(),
        newId: () => randomUUID(),
      }),
    );
    if (status !== 'failed') {
      this.renderVisibleEditors();
    }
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
    const range = selectionToLineRange(editor.selection);
    if (!range) {
      void vscode.window.showWarningMessage('Human Review Marker: Select one or more lines first.');
      return;
    }

    const lines = getDocumentLines(document);
    await this.store.ensureFolderLoaded(target.folder);
    const status = await this.store.updateFileMarks(target.folder, target.relativePath, (current) =>
      clearMarksInRange(current, lines, range.startLine, range.endLine, () => randomUUID()),
    );
    if (status !== 'failed') {
      this.renderVisibleEditors();
    }
  }

  async clearFileMarks(): Promise<void> {
    const editor = vscode.window.activeTextEditor;
    if (!editor) {
      void vscode.window.showWarningMessage('Human Review Marker: Open a text file first.');
      return;
    }
    const target = this.resolveDocument(editor.document);
    if (!target) {
      void vscode.window.showWarningMessage(
        'Human Review Marker: Review marks can only be saved for files inside an open workspace folder on the local file system.',
      );
      return;
    }
    await this.store.ensureFolderLoaded(target.folder);
    const status = await this.store.updateFileMarks(target.folder, target.relativePath, () => []);
    if (status !== 'failed') {
      this.renderVisibleEditors();
    }
  }

  dispose(): void {
    if (this.disposed) {
      return;
    }
    this.disposed = true;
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
      vscode.workspace.onDidChangeConfiguration((event) => {
        if (!event.affectsConfiguration('reviewMarker')) {
          return;
        }
        this.recreateDecorationTypes();
        this.renderVisibleEditors();
      }),
      vscode.workspace.onDidOpenTextDocument((document) => {
        void this.runSafely('open check', async () => {
          await this.validateDocument(document);
          this.renderVisibleEditors();
        });
      }),
      vscode.workspace.onDidChangeTextDocument((event) => this.handleDocumentChanged(event)),
      vscode.workspace.onDidSaveTextDocument((document) => {
        void this.runSafely('save check', async () => {
          await this.validateDocument(document);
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
    this.store.removeFolders(event.removed);
    for (const folder of event.added) {
      await this.store.ensureFolderLoaded(folder);
    }
    for (const document of vscode.workspace.textDocuments) {
      await this.validateDocument(document);
    }
    this.renderVisibleEditors();
  }

  private handleDocumentChanged(event: vscode.TextDocumentChangeEvent): void {
    const document = event.document;
    const target = this.resolveDocument(document);
    if (!target) {
      return;
    }
    if (event.contentChanges.length === 0) {
      return;
    }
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
    void this.runSafely('document change', () => this.applyDocumentChanges(target, changes, linesAfter));
  }

  private async applyDocumentChanges(
    target: DocumentTarget,
    changes: readonly TextChange[],
    linesAfter: readonly string[],
  ): Promise<void> {
    await this.store.ensureFolderLoaded(target.folder);
    let removedCount = 0;
    const status = await this.store.updateFileMarks(target.folder, target.relativePath, (current) => {
      const updated = applyTextChangesToMarks(current, changes, linesAfter);
      removedCount = current.length - updated.length;
      return updated;
    });
    if (status === 'written' && removedCount > 0) {
      this.output.appendLine(
        `[review] Removed ${removedCount} mark(s) from ${target.relativePath} because marked content changed.`,
      );
    }
    if (status !== 'failed') {
      this.renderVisibleEditors();
    }
  }

  private async validateDocument(document: vscode.TextDocument): Promise<void> {
    const target = this.resolveDocument(document);
    if (!target) {
      return;
    }
    const lines = getDocumentLines(document);
    await this.store.ensureFolderLoaded(target.folder);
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

    const storedMarks = this.store.getMarks(target.folder, target.relativePath);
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
