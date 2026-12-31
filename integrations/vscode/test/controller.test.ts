import * as path from 'node:path';
import type * as vscode from 'vscode';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ReviewMarkerController } from '../src/controller';
import { hashMarkedLines } from '../src/core/hash';
import type { MarksTransactionStatus } from '../src/core/marks-persistence';
import type { Mark } from '../src/core/types';
import type { MarkStore } from '../src/store';
import {
  emitChangeTextDocument,
  emitCloseTextDocument,
  emitOpenTextDocument,
  emitRenameFiles,
  emitSaveDocument,
  emitWillSaveDocument,
  emitWindowState,
  resetVscodeMock,
  vscodeMockState,
} from './vscode-mock';

const ROOT = path.resolve('/workspace');

class FakeStore {
  readonly marks = new Map<string, Mark[]>();
  readonly trackedPaths = new Set<string>();
  readonly calls: string[] = [];
  updateCalls = 0;
  nextUpdateStatus: MarksTransactionStatus = 'written';
  onReload: (() => void) | undefined;
  updateGate: Promise<void> | undefined;
  beforeMutate: (() => void) | undefined;
  renameGate: Promise<void> | undefined;

  async ensureFolderLoaded(): Promise<void> {}

  isFolderLoaded(): boolean {
    return true;
  }

  getMarks(_folder: unknown, relativePath: string): readonly Mark[] {
    return this.marks.get(relativePath) ?? [];
  }

  getTrackedFilePaths(): readonly string[] {
    return [...this.trackedPaths];
  }

  async reloadFolder(): Promise<boolean> {
    this.calls.push('reloadFolder');
    this.onReload?.();
    return true;
  }

  async updateFileMarks(
    _folder: unknown,
    relativePath: string,
    mutate: (current: readonly Mark[]) => readonly Mark[],
  ): Promise<MarksTransactionStatus> {
    this.updateCalls += 1;
    this.calls.push(`update:${relativePath}`);
    if (this.updateGate) {
      await this.updateGate;
    }
    if (this.nextUpdateStatus === 'failed') {
      return 'failed';
    }
    this.beforeMutate?.();
    const next = mutate(this.marks.get(relativePath) ?? []);
    if (next.length === 0) {
      this.marks.delete(relativePath);
    } else {
      this.marks.set(relativePath, [...next]);
    }
    return this.nextUpdateStatus;
  }

  async deleteFileMarksForPaths(
    _folder: unknown,
    relativePaths: readonly string[],
  ): Promise<{ status: MarksTransactionStatus; removedMarks: number }> {
    this.calls.push(`delete:${relativePaths.join(',')}`);
    let removedMarks = 0;
    for (const relativePath of relativePaths) {
      for (const key of [...this.marks.keys()]) {
        if (key === relativePath || key.startsWith(`${relativePath}/`)) {
          removedMarks += this.marks.get(key)?.length ?? 0;
          this.marks.delete(key);
          this.trackedPaths.delete(key);
        }
      }
    }
    return { status: 'written', removedMarks };
  }

  async renameFiles(
    files: readonly {
      oldUri: { fsPath: string };
      newUri: { fsPath: string };
    }[],
  ): Promise<void> {
    this.calls.push('renameFiles');
    if (this.renameGate) {
      await this.renameGate;
    }
    const relativeOf = (uri: { fsPath: string }): string | undefined => {
      const relative = path.relative(ROOT, uri.fsPath);
      if (!relative || relative.startsWith('..') || path.isAbsolute(relative)) {
        return undefined;
      }
      return relative.split(path.sep).join('/');
    };
    for (const { oldUri, newUri } of files) {
      const oldRelative = relativeOf(oldUri);
      const newRelative = relativeOf(newUri);
      if (!oldRelative || !newRelative) {
        continue;
      }
      const movedMarks: [string, Mark[]][] = [];
      for (const key of [...this.marks.keys()]) {
        let target: string | undefined;
        if (key === oldRelative) {
          target = newRelative;
        } else if (key.startsWith(`${oldRelative}/`)) {
          target = `${newRelative}/${key.slice(oldRelative.length + 1)}`;
        }
        if (target === undefined) {
          continue;
        }
        movedMarks.push([target, this.marks.get(key)!]);
        this.marks.delete(key);
      }
      for (const [target, marks] of movedMarks) {
        this.marks.set(target, marks);
      }
      const movedTracked: string[] = [];
      for (const key of [...this.trackedPaths]) {
        let target: string | undefined;
        if (key === oldRelative) {
          target = newRelative;
        } else if (key.startsWith(`${oldRelative}/`)) {
          target = `${newRelative}/${key.slice(oldRelative.length + 1)}`;
        }
        if (target === undefined) {
          continue;
        }
        movedTracked.push(target);
        this.trackedPaths.delete(key);
      }
      for (const target of movedTracked) {
        this.trackedPaths.add(target);
      }
    }
  }
}

function createUri(fsPath: string) {
  return {
    scheme: 'file',
    fsPath,
    path: fsPath,
    toString: () => `file://${fsPath}`,
  };
}

function createFolder() {
  const uri = createUri(ROOT);
  return { uri, name: 'workspace', index: 0 };
}

function createDocument(uri: ReturnType<typeof createUri>, lines: string[], isDirty: boolean) {
  const text = lines.join('\n');
  return {
    uri,
    isDirty,
    lineCount: lines.length,
    lineAt(line: number) {
      return { text: lines[line] ?? '' };
    },
    getText() {
      return text;
    },
  };
}

function createMutableDocument(
  uri: ReturnType<typeof createUri>,
  initialLines: string[],
  initialDirty: boolean,
) {
  let lines = [...initialLines];
  let text = lines.join('\n');
  return {
    uri,
    isDirty: initialDirty,
    get lineCount() {
      return lines.length;
    },
    lineAt(line: number) {
      return { text: lines[line] ?? '' };
    },
    getText() {
      return text;
    },
    setLines(nextLines: string[]) {
      lines = [...nextLines];
      text = lines.join('\n');
    },
  };
}

function createLineMark(
  id: string,
  startLine: number,
  endLine: number,
  lines: readonly string[],
  state: Mark['state'] = 'reviewed',
): Mark {
  return {
    id,
    startLine,
    endLine,
    state,
    textHash: hashMarkedLines(lines, startLine, endLine),
    markedAt: '2026-12-27T10:00:00.000Z',
  };
}

function decorationLineRanges(
  editor: ReturnType<typeof createEditor>,
  state: 'reviewed' | 'question',
): { startLine: number; endLine: number }[] {
  const lastRender = editor.decorationCalls.slice(-2);
  const call = state === 'reviewed' ? lastRender[0] : lastRender[1];
  return (call?.options ?? []).map((option) => {
    const range = (option as { range: { startLine: number; endLine: number } }).range;
    return { startLine: range.startLine, endLine: range.endLine };
  });
}

function createEditor(document: ReturnType<typeof createDocument>) {
  const decorationCalls: { options: unknown[] }[] = [];
  return {
    document,
    selection: { start: { line: 0, character: 0 }, end: { line: 0, character: 0 } },
    setDecorations(_type: unknown, options: unknown[]) {
      decorationCalls.push({ options });
    },
    decorationCalls,
  };
}

function createMark(id: string, text: string, state: Mark['state'] = 'reviewed'): Mark {
  return {
    id,
    startLine: 0,
    endLine: 0,
    state,
    textHash: hashMarkedLines([text], 0, 0),
    markedAt: '2026-12-27T10:00:00.000Z',
  };
}

async function flushAsyncWork(): Promise<void> {
  for (let index = 0; index < 25; index += 1) {
    await new Promise((resolve) => setImmediate(resolve));
  }
}

function inspectController(controller: ReviewMarkerController) {
  return controller as unknown as {
    drafts: Map<string, { marks: readonly Mark[] }>;
    documentStates: Map<string, string>;
    pendingSaveAttempts: Map<string, unknown>;
    committingDraftKeys: Set<string>;
    recentlyClosedDrafts: Map<
      string,
      { draft: { marks: readonly Mark[] }; expiresTimer: ReturnType<typeof setTimeout> }
    >;
    pendingCommitDrafts: Map<
      string,
      {
        key: string;
        draft: { marks: readonly Mark[] };
        retryCount: number;
        target: { folder: unknown; relativePath: string };
        retryTimer?: ReturnType<typeof setTimeout>;
      }
    >;
  };
}

function emitBufferChange(
  document: ReturnType<typeof createMutableDocument>,
  nextLines: string[],
  options: {
    isDirty?: boolean;
    reason?: number;
    contentChanges?: unknown[];
  } = {},
): void {
  document.setLines(nextLines);
  if (options.isDirty !== undefined) {
    document.isDirty = options.isDirty;
  }
  emitChangeTextDocument({
    document,
    contentChanges: options.contentChanges ?? [],
    reason: options.reason,
  });
}

function lineRange(startLine: number, endLine: number, text: string) {
  return {
    range: {
      start: { line: startLine, character: 0 },
      end: { line: endLine, character: 0 },
    },
    text,
  };
}

function prepareWorkspaceDocument(
  relativePath: string,
  initialLines: string[],
  isDirty: boolean,
) {
  const folder = createFolder();
  const document = createMutableDocument(
    createUri(path.join(ROOT, relativePath)),
    initialLines,
    isDirty,
  );
  const editor = createEditor(document);
  vscodeMockState.workspaceFolders = [folder];
  vscodeMockState.textDocuments = [document];
  vscodeMockState.activeTextEditor = editor;
  vscodeMockState.visibleTextEditors = [editor];
  vscodeMockState.findWorkspaceFolder = (uri: { fsPath: string }) =>
    uri.fsPath.startsWith(ROOT) ? folder : undefined;
  return { folder, document, editor, key: `file://${path.join(ROOT, relativePath)}` };
}

function selectEditorLines(
  editor: ReturnType<typeof createEditor>,
  startLine: number,
  endLine: number = startLine,
): void {
  editor.selection = {
    start: { line: startLine, character: 0 },
    end: { line: endLine, character: 1 },
  };
}

function setDiskText(text: string): void {
  vscodeMockState.readFile = async () => new TextEncoder().encode(text);
}

function setDiskTextByPath(textByPath: Record<string, string>): void {
  vscodeMockState.readFile = async (uri: { fsPath: string }) => {
    const relative = path.relative(ROOT, uri.fsPath).split(path.sep).join('/');
    const text = textByPath[relative];
    if (text === undefined) {
      const error = new Error('not found') as Error & { code: string };
      error.code = 'FileNotFound';
      throw error;
    }
    return new TextEncoder().encode(text);
  };
}

describe('ReviewMarkerController', () => {
  const controllers: ReviewMarkerController[] = [];

  beforeEach(() => {
    resetVscodeMock();
  });

  afterEach(() => {
    for (const controller of controllers) {
      controller.dispose();
    }
    controllers.length = 0;
    vi.useRealTimers();
  });

  function createController(store: FakeStore) {
    const outputLines: string[] = [];
    const output = {
      appendLine(line: string) {
        outputLines.push(line);
      },
      dispose() {},
    } as unknown as vscode.OutputChannel;
    const controller = new ReviewMarkerController({
      extensionUri: createUri(path.join(ROOT, 'extension')) as unknown as vscode.Uri,
      store: store as unknown as MarkStore,
      output,
    });
    controllers.push(controller);
    return { controller, outputLines };
  }

  it('reloads marks and cleans missing and stale sources when the window regains focus', async () => {
    const folder = createFolder();
    const store = new FakeStore();
    const prunedPath = path.join(ROOT, 'src', 'pruned.ts');
    const orphanPath = path.join(ROOT, 'src', 'orphan.ts');
    const cleanPath = path.join(ROOT, 'src', 'clean.ts');
    const prunedRelative = 'src/pruned.ts';
    const orphanRelative = 'src/orphan.ts';
    const cleanRelative = 'src/clean.ts';

    store.trackedPaths.add(prunedRelative);
    store.trackedPaths.add(orphanRelative);
    store.trackedPaths.add(cleanRelative);
    store.marks.set(prunedRelative, [createMark('pruned', 'const removed = 1;')]);
    store.marks.set(orphanRelative, [createMark('orphan', 'const gone = 1;')]);
    store.marks.set(cleanRelative, [createMark('clean', 'const one = 1;')]);
    store.onReload = () => {
      store.marks.set(cleanRelative, [createMark('external', 'const one = 1;', 'question')]);
    };

    const cleanDocument = createDocument(createUri(cleanPath), ['const one = 1;'], false);
    const cleanEditor = createEditor(cleanDocument);
    vscodeMockState.workspaceFolders = [folder];
    vscodeMockState.textDocuments = [cleanDocument];
    vscodeMockState.visibleTextEditors = [cleanEditor];
    vscodeMockState.findWorkspaceFolder = (uri: { fsPath: string }) =>
      uri.fsPath.startsWith(ROOT) ? folder : undefined;
    vscodeMockState.stat = async (uri: { fsPath: string }) => {
      if (uri.fsPath === orphanPath) {
        const error = new Error('not found') as Error & { code: string };
        error.code = 'FileNotFound';
        throw error;
      }
      return { type: 1 };
    };
    vscodeMockState.readFile = async (uri: { fsPath: string }) => {
      if (uri.fsPath === prunedPath) {
        return new TextEncoder().encode('const changed = 1;\n');
      }
      if (uri.fsPath === cleanPath) {
        return new TextEncoder().encode('const one = 1;\n');
      }
      return new TextEncoder().encode('');
    };

    createController(store);
    emitWindowState(true);
    await flushAsyncWork();

    expect(store.calls[0]).toBe('reloadFolder');
    expect(store.calls).toContain(`delete:${orphanRelative}`);
    expect(store.calls.indexOf('reloadFolder')).toBeLessThan(
      store.calls.indexOf(`delete:${orphanRelative}`),
    );
    expect(store.marks.has(prunedRelative)).toBe(false);
    expect(store.marks.has(orphanRelative)).toBe(false);
    expect(store.marks.get(cleanRelative)).toEqual([
      expect.objectContaining({ id: 'external', state: 'question' }),
    ]);
    expect(cleanEditor.decorationCalls.some((call) => call.options.length === 1)).toBe(true);
  });

  async function prepareDirtyDraft(store: FakeStore) {
    const samplePath = path.join(ROOT, 'sample.ts');
    const document = createDocument(createUri(samplePath), ['alpha', 'beta'], true);
    const editor = createEditor(document);
    editor.selection = { start: { line: 0, character: 0 }, end: { line: 0, character: 5 } };
    vscodeMockState.workspaceFolders = [createFolder()];
    vscodeMockState.textDocuments = [document];
    vscodeMockState.activeTextEditor = editor;
    vscodeMockState.visibleTextEditors = [editor];
    vscodeMockState.findWorkspaceFolder = (uri: { fsPath: string }) =>
      uri.fsPath.startsWith(ROOT) ? vscodeMockState.workspaceFolders[0] : undefined;
    vscodeMockState.readFile = async () => new TextEncoder().encode('alpha\nbeta');

    const { controller, outputLines } = createController(store);
    await controller.markState('reviewed');
    expect(store.updateCalls).toBe(0);
    return { controller, document, outputLines };
  }

  it('skips the save commit while the document stays dirty and commits on a later clean save', async () => {
    const store = new FakeStore();
    const { document } = await prepareDirtyDraft(store);

    emitWillSaveDocument(document);
    emitSaveDocument(document);
    await flushAsyncWork();
    expect(store.updateCalls).toBe(0);

    document.isDirty = false;
    emitWillSaveDocument(document);
    emitSaveDocument(document);
    await flushAsyncWork();

    expect(store.updateCalls).toBe(1);
    expect(store.marks.get('sample.ts')).toEqual([
      expect.objectContaining({ startLine: 0, endLine: 0, state: 'reviewed' }),
    ]);
  });

  it('keeps clean state on store marks after a failed commit and retries automatically', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    const store = new FakeStore();
    const { controller, document, outputLines } = await prepareDirtyDraft(store);

    document.isDirty = false;
    store.nextUpdateStatus = 'failed';
    emitWillSaveDocument(document);
    emitSaveDocument(document);
    await flushAsyncWork();

    expect(store.updateCalls).toBe(1);
    expect(store.marks.has('sample.ts')).toBe(false);
    expect(outputLines.join('\n')).toContain('Failed to commit mark draft');
    expect(inspectController(controller).drafts.has('file://' + path.join(ROOT, 'sample.ts'))).toBe(
      false,
    );

    const externalMark = createLineMark('external', 1, 1, ['alpha', 'beta'], 'question');
    store.marks.set('sample.ts', [externalMark]);
    emitOpenTextDocument(document);
    await flushAsyncWork();
    const editor = vscodeMockState.activeTextEditor;
    expect(decorationLineRanges(editor, 'reviewed')).toEqual([]);
    expect(decorationLineRanges(editor, 'question')).toEqual([{ startLine: 1, endLine: 1 }]);

    store.nextUpdateStatus = 'written';
    await vi.advanceTimersByTimeAsync(2_100);
    await flushAsyncWork();

    expect(store.marks.get('sample.ts')).toEqual([
      expect.objectContaining({ startLine: 0, endLine: 0, state: 'reviewed' }),
      expect.objectContaining({ id: 'external', startLine: 1, endLine: 1, state: 'question' }),
    ]);
  });

  it('aligns an existing dirty document to the persisted source during initialize', async () => {
    const store = new FakeStore();
    const folder = createFolder();
    const sourceLines = ['a', 'b', 'c', 'd', ''];
    const bufferLines = ['// unsaved', 'a', 'b', 'c', 'd', ''];
    const baselineMark = createLineMark('m1', 2, 2, sourceLines);
    store.marks.set('h.ts', [baselineMark]);
    const document = createMutableDocument(
      createUri(path.join(ROOT, 'h.ts')),
      bufferLines,
      true,
    );
    const editor = createEditor(document);
    vscodeMockState.workspaceFolders = [folder];
    vscodeMockState.textDocuments = [document];
    vscodeMockState.visibleTextEditors = [editor];
    vscodeMockState.findWorkspaceFolder = (uri: { fsPath: string }) =>
      uri.fsPath.startsWith(ROOT) ? folder : undefined;
    vscodeMockState.readFile = async () => new TextEncoder().encode(sourceLines.join('\n'));

    const { controller } = createController(store);
    await controller.initialize();

    expect(decorationLineRanges(editor, 'reviewed')).toEqual([{ startLine: 3, endLine: 3 }]);

    const savedText = bufferLines.join('\n');
    document.isDirty = false;
    vscodeMockState.readFile = async () => new TextEncoder().encode(savedText);
    emitSaveDocument(document);
    await flushAsyncWork();

    expect(store.marks.get('h.ts')).toEqual([
      expect.objectContaining({
        id: 'm1',
        startLine: 3,
        endLine: 3,
        textHash: baselineMark.textHash,
      }),
    ]);
  });

  it('builds an aligned draft when a command runs on an already dirty document', async () => {
    const store = new FakeStore();
    const folder = createFolder();
    const sourceLines = ['alpha', 'beta', 'gamma', ''];
    const bufferLines = ['// top', 'alpha', 'beta', 'gamma', ''];
    const baselineMark = createLineMark('m1', 1, 1, sourceLines);
    store.marks.set('cmd.ts', [baselineMark]);
    const document = createMutableDocument(
      createUri(path.join(ROOT, 'cmd.ts')),
      bufferLines,
      true,
    );
    const editor = createEditor(document);
    editor.selection = { start: { line: 0, character: 0 }, end: { line: 0, character: 6 } };
    vscodeMockState.workspaceFolders = [folder];
    vscodeMockState.textDocuments = [document];
    vscodeMockState.activeTextEditor = editor;
    vscodeMockState.visibleTextEditors = [editor];
    vscodeMockState.findWorkspaceFolder = (uri: { fsPath: string }) =>
      uri.fsPath.startsWith(ROOT) ? folder : undefined;
    vscodeMockState.readFile = async () => new TextEncoder().encode(sourceLines.join('\n'));

    const { controller } = createController(store);
    await controller.markState('question');

    expect(store.updateCalls).toBe(0);
    expect(decorationLineRanges(editor, 'question')).toEqual([{ startLine: 0, endLine: 0 }]);
    expect(decorationLineRanges(editor, 'reviewed')).toEqual([{ startLine: 2, endLine: 2 }]);

    const savedText = bufferLines.join('\n');
    document.isDirty = false;
    vscodeMockState.readFile = async () => new TextEncoder().encode(savedText);
    emitSaveDocument(document);
    await flushAsyncWork();

    expect(store.marks.get('cmd.ts')).toEqual([
      expect.objectContaining({ startLine: 0, endLine: 0, state: 'question' }),
      expect.objectContaining({
        id: 'm1',
        startLine: 2,
        endLine: 2,
        state: 'reviewed',
        textHash: baselineMark.textHash,
      }),
    ]);
  });

  it('keeps the newer change-event draft when the source read resolves late', async () => {
    const store = new FakeStore();
    const folder = createFolder();
    const sourceLines = ['a', 'b', 'c', 'd', ''];
    const baselineMark = createLineMark('m1', 2, 2, sourceLines);
    store.marks.set('race.ts', [baselineMark]);
    const document = createMutableDocument(
      createUri(path.join(ROOT, 'race.ts')),
      sourceLines,
      true,
    );
    const editor = createEditor(document);
    editor.selection = { start: { line: 0, character: 0 }, end: { line: 0, character: 4 } };
    vscodeMockState.workspaceFolders = [folder];
    vscodeMockState.textDocuments = [document];
    vscodeMockState.activeTextEditor = editor;
    vscodeMockState.visibleTextEditors = [editor];
    vscodeMockState.findWorkspaceFolder = (uri: { fsPath: string }) =>
      uri.fsPath.startsWith(ROOT) ? folder : undefined;

    let releaseRead: (() => void) | undefined;
    const readGate = new Promise<void>((resolve) => {
      releaseRead = resolve;
    });
    vscodeMockState.readFile = async () => {
      await readGate;
      return new TextEncoder().encode(sourceLines.join('\n'));
    };

    const { controller } = createController(store);
    const markPromise = controller.markState('question');
    await flushAsyncWork();

    document.setLines(['// late', ...sourceLines]);
    emitChangeTextDocument({
      document,
      contentChanges: [
        {
          range: {
            start: { line: 0, character: 0 },
            end: { line: 0, character: 0 },
          },
          text: '// late\n',
        },
      ],
    });
    releaseRead?.();
    await markPromise;
    await flushAsyncWork();

    expect(decorationLineRanges(editor, 'reviewed')).toEqual([{ startLine: 3, endLine: 3 }]);
    expect(decorationLineRanges(editor, 'question')).toEqual([{ startLine: 0, endLine: 0 }]);
  });

  it('clears the draft and renders store marks when a commit fails while a clean reconcile is still pending', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    const store = new FakeStore();
    const sourceLines = ['alpha', 'beta', ''];
    const { document, editor, key } = prepareWorkspaceDocument('gap1.ts', sourceLines, true);
    setDiskText(sourceLines.join('\n'));
    const { controller } = createController(store);
    selectEditorLines(editor, 0);
    await controller.markState('reviewed');
    expect(inspectController(controller).drafts.has(key)).toBe(true);

    let readCalls = 0;
    let releaseFirstRead: (() => void) | undefined;
    const firstReadGate = new Promise<void>((resolve) => {
      releaseFirstRead = resolve;
    });
    vscodeMockState.readFile = async () => {
      readCalls += 1;
      if (readCalls === 1) {
        await firstReadGate;
      }
      return new TextEncoder().encode(sourceLines.join('\n'));
    };

    document.isDirty = false;
    emitWillSaveDocument(document);
    emitChangeTextDocument({ document, contentChanges: [] });
    await flushAsyncWork();
    expect(readCalls).toBe(1);

    store.nextUpdateStatus = 'failed';
    emitSaveDocument(document);
    await flushAsyncWork();

    expect(inspectController(controller).drafts.has(key)).toBe(false);
    expect(decorationLineRanges(editor, 'reviewed')).toEqual([]);
    expect(store.marks.has('gap1.ts')).toBe(false);

    releaseFirstRead?.();
    await flushAsyncWork();
    expect(inspectController(controller).drafts.has(key)).toBe(false);
    expect(decorationLineRanges(editor, 'reviewed')).toEqual([]);
  });

  it('freezes in-place pruning while a failed commit awaits retry and merges it on retry', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    const store = new FakeStore();
    const sourceLines = ['alpha', 'beta', ''];
    const baselineMark = createLineMark('m1', 0, 0, sourceLines);
    store.marks.set('gap2.ts', [baselineMark]);
    store.trackedPaths.add('gap2.ts');
    const { folder, document, editor, key } = prepareWorkspaceDocument('gap2.ts', sourceLines, false);
    setDiskText(sourceLines.join('\n'));
    const { controller } = createController(store);
    await controller.initialize();
    expect(inspectController(controller).drafts.has(key)).toBe(false);

    const shiftedLines = ['// top', ...sourceLines];
    emitBufferChange(document, shiftedLines, {
      isDirty: true,
      contentChanges: [lineRange(0, 0, '// top\n')],
    });
    await flushAsyncWork();
    selectEditorLines(editor, 0);
    await controller.markState('question');
    expect(store.updateCalls).toBe(0);

    const savedText = shiftedLines.join('\n');
    setDiskText(savedText);
    document.isDirty = false;
    store.nextUpdateStatus = 'failed';
    emitWillSaveDocument(document);
    emitSaveDocument(document);
    await flushAsyncWork();

    expect(store.updateCalls).toBe(1);
    expect(store.marks.get('gap2.ts')).toEqual([baselineMark]);
    expect(inspectController(controller).drafts.has(key)).toBe(false);

    store.nextUpdateStatus = 'written';
    await vi.advanceTimersByTimeAsync(60);
    await flushAsyncWork();
    expect(store.updateCalls).toBe(1);
    expect(store.marks.get('gap2.ts')).toEqual([baselineMark]);

    await (
      controller as unknown as {
        pruneStaleMarksForSource(
          folder: unknown,
          relativePath: string,
          uri: unknown,
        ): Promise<void>;
      }
    ).pruneStaleMarksForSource(folder, 'gap2.ts', createUri(path.join(ROOT, 'gap2.ts')));
    expect(store.updateCalls).toBe(1);
    expect(store.marks.get('gap2.ts')).toEqual([baselineMark]);

    emitWindowState(true);
    await flushAsyncWork();
    expect(store.updateCalls).toBe(1);
    expect(store.marks.get('gap2.ts')).toEqual([baselineMark]);

    await vi.advanceTimersByTimeAsync(0);
    await flushAsyncWork();

    const mergedMarks = store.marks.get('gap2.ts') ?? [];
    expect(mergedMarks.map((mark) => [mark.startLine, mark.endLine, mark.state])).toEqual([
      [0, 0, 'question'],
      [1, 1, 'reviewed'],
    ]);
    expect(mergedMarks.find((mark) => mark.state === 'reviewed')?.id).toBe('m1');
    expect(mergedMarks.find((mark) => mark.state === 'reviewed')?.textHash).toBe(
      baselineMark.textHash,
    );
  });

  it('keeps the shifted draft when input resumes between setDirty(false) and onDidSave', async () => {
    const store = new FakeStore();
    const sourceLines = ['alpha', 'beta', 'gamma', ''];
    const baselineMark = createLineMark('m1', 0, 0, sourceLines);
    store.marks.set('gap3.ts', [baselineMark]);
    const { document, editor, key } = prepareWorkspaceDocument('gap3.ts', sourceLines, false);
    setDiskText(sourceLines.join('\n'));
    const { controller } = createController(store);
    await controller.initialize();

    const firstDirtyLines = ['// top', ...sourceLines];
    emitBufferChange(document, firstDirtyLines, {
      isDirty: true,
      contentChanges: [lineRange(0, 0, '// top\n')],
    });
    await flushAsyncWork();
    selectEditorLines(editor, 3);
    await controller.markState('question');

    const firstSavedText = firstDirtyLines.join('\n');
    setDiskText(firstSavedText);
    document.isDirty = false;
    emitWillSaveDocument(document);
    emitChangeTextDocument({ document, contentChanges: [] });
    await flushAsyncWork();

    expect(inspectController(controller).documentStates.get(key)).toBe('clean');
    expect(inspectController(controller).drafts.has(key)).toBe(true);
    expect(decorationLineRanges(editor, 'reviewed')).toEqual([]);
    expect(decorationLineRanges(editor, 'question')).toEqual([]);

    const secondDirtyLines = ['// second', ...firstDirtyLines];
    emitBufferChange(document, secondDirtyLines, {
      isDirty: true,
      contentChanges: [lineRange(0, 0, '// second\n')],
    });
    await flushAsyncWork();

    expect(inspectController(controller).documentStates.get(key)).toBe('dirty');
    expect(decorationLineRanges(editor, 'reviewed')).toEqual([{ startLine: 2, endLine: 2 }]);
    expect(decorationLineRanges(editor, 'question')).toEqual([{ startLine: 4, endLine: 4 }]);

    emitSaveDocument(document);
    await flushAsyncWork();
    expect(store.updateCalls).toBe(0);
    expect(inspectController(controller).drafts.has(key)).toBe(true);

    const secondSavedText = secondDirtyLines.join('\n');
    setDiskText(secondSavedText);
    document.isDirty = false;
    emitWillSaveDocument(document);
    emitSaveDocument(document);
    await flushAsyncWork();

    expect(store.updateCalls).toBe(1);
    const merged = store.marks.get('gap3.ts') ?? [];
    expect(merged.map((mark) => [mark.startLine, mark.endLine, mark.state])).toEqual([
      [2, 2, 'reviewed'],
      [4, 4, 'question'],
    ]);
    expect(merged[0]?.id).toBe('m1');
    expect(merged[0]?.textHash).toBe(baselineMark.textHash);
  });

  it('skips clean validation when the document becomes dirty or a save is pending before the timer fires', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    const store = new FakeStore();
    const sourceLines = ['alpha', 'beta', ''];
    const staleMark: Mark = {
      id: 'stale',
      startLine: 0,
      endLine: 0,
      state: 'reviewed',
      textHash: hashMarkedLines(['different'], 0, 0),
      markedAt: '2026-12-27T10:00:00.000Z',
    };
    store.marks.set('gap4.ts', [staleMark]);
    const { document } = prepareWorkspaceDocument('gap4.ts', sourceLines, false);
    setDiskText(sourceLines.join('\n'));
    const { controller } = createController(store);

    emitOpenTextDocument(document);
    await flushAsyncWork();
    document.isDirty = true;
    emitWillSaveDocument(document);
    await vi.advanceTimersByTimeAsync(60);
    await flushAsyncWork();
    expect(store.updateCalls).toBe(0);
    expect(store.marks.get('gap4.ts')).toEqual([staleMark]);

    emitOpenTextDocument(document);
    await flushAsyncWork();
    await vi.advanceTimersByTimeAsync(60);
    await flushAsyncWork();
    expect(store.updateCalls).toBe(0);
    expect(store.marks.get('gap4.ts')).toEqual([staleMark]);
    expect(inspectController(controller).drafts.has('file://' + path.join(ROOT, 'gap4.ts'))).toBe(
      true,
    );
  });

  it('rechecks the document inside the clean validation transaction before removing marks', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    const store = new FakeStore();
    const sourceLines = ['alpha', 'beta', ''];
    const staleMark: Mark = {
      id: 'stale',
      startLine: 0,
      endLine: 0,
      state: 'reviewed',
      textHash: hashMarkedLines(['different'], 0, 0),
      markedAt: '2026-12-27T10:00:00.000Z',
    };
    store.marks.set('gap4b.ts', [staleMark]);
    const { document } = prepareWorkspaceDocument('gap4b.ts', sourceLines, false);
    setDiskText(sourceLines.join('\n'));
    const { controller } = createController(store);
    store.beforeMutate = () => {
      document.isDirty = true;
    };

    emitOpenTextDocument(document);
    await flushAsyncWork();
    await vi.advanceTimersByTimeAsync(60);
    await flushAsyncWork();

    expect(store.updateCalls).toBe(1);
    expect(store.marks.get('gap4b.ts')).toEqual([staleMark]);
    expect(inspectController(controller).documentStates.size).toBeGreaterThan(0);
  });

  it('drops the abandoned draft on Revert and never writes it on later saves', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    const store = new FakeStore();
    const sourceLines = ['alpha', 'beta', 'gamma', 'delta', ''];
    const baselineMark = createLineMark('m1', 1, 1, sourceLines);
    store.marks.set('discard.ts', [baselineMark]);
    const { document, editor, key } = prepareWorkspaceDocument('discard.ts', sourceLines, false);
    setDiskText(sourceLines.join('\n'));
    const { controller } = createController(store);
    emitOpenTextDocument(document);
    await flushAsyncWork();
    await vi.advanceTimersByTimeAsync(60);
    await flushAsyncWork();
    store.updateCalls = 0;

    const dirtyLines = [...sourceLines];
    dirtyLines[3] = 'delta local dirty';
    emitBufferChange(document, dirtyLines, {
      isDirty: true,
      contentChanges: [
        {
          range: { start: { line: 3, character: 0 }, end: { line: 3, character: 5 } },
          text: 'delta local dirty',
        },
      ],
    });
    await flushAsyncWork();
    selectEditorLines(editor, 0);
    await controller.markState('question');
    expect(store.marks.get('discard.ts')).toEqual([baselineMark]);
    expect(store.updateCalls).toBe(0);

    emitWillSaveDocument(document);
    await flushAsyncWork();
    expect(inspectController(controller).pendingSaveAttempts.has(key)).toBe(true);
    expect(inspectController(controller).drafts.has(key)).toBe(true);

    emitBufferChange(document, sourceLines, {
      isDirty: false,
      contentChanges: [
        {
          range: { start: { line: 3, character: 0 }, end: { line: 3, character: 17 } },
          text: 'delta',
        },
      ],
    });
    await flushAsyncWork();

    expect(inspectController(controller).pendingSaveAttempts.has(key)).toBe(false);
    expect(inspectController(controller).drafts.has(key)).toBe(false);
    expect(inspectController(controller).documentStates.get(key)).toBe('clean');
    expect(decorationLineRanges(editor, 'reviewed')).toEqual([{ startLine: 1, endLine: 1 }]);
    expect(decorationLineRanges(editor, 'question')).toEqual([]);
    expect(store.marks.get('discard.ts')).toEqual([baselineMark]);

    const unrelatedLines = [...sourceLines];
    unrelatedLines[3] = 'delta unrelated';
    emitBufferChange(document, unrelatedLines, {
      isDirty: true,
      contentChanges: [
        {
          range: { start: { line: 3, character: 0 }, end: { line: 3, character: 5 } },
          text: 'delta unrelated',
        },
      ],
    });
    await flushAsyncWork();
    const savedText = unrelatedLines.join('\n');
    setDiskText(savedText);
    document.isDirty = false;
    emitWillSaveDocument(document);
    emitSaveDocument(document);
    await flushAsyncWork();

    expect(store.marks.get('discard.ts')).toEqual([
      expect.objectContaining({ id: 'm1', startLine: 1, endLine: 1, state: 'reviewed' }),
    ]);

    await vi.advanceTimersByTimeAsync(6_000);
    await flushAsyncWork();
    expect(store.marks.get('discard.ts')).toEqual([
      expect.objectContaining({ id: 'm1', startLine: 1, endLine: 1, state: 'reviewed' }),
    ]);

    const externalMark = createLineMark('external', 2, 2, unrelatedLines, 'question');
    store.marks.set('discard.ts', [externalMark]);
    emitOpenTextDocument(document);
    await flushAsyncWork();
    expect(decorationLineRanges(editor, 'reviewed')).toEqual([]);
    expect(decorationLineRanges(editor, 'question')).toEqual([{ startLine: 2, endLine: 2 }]);
  });

  it('retries a failed commit immediately when the window regains focus', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    const store = new FakeStore();
    const sourceLines = ['alpha', 'beta', ''];
    const { document, editor } = prepareWorkspaceDocument('focus.ts', sourceLines, true);
    setDiskText(sourceLines.join('\n'));
    const { controller } = createController(store);
    selectEditorLines(editor, 0);
    await controller.markState('reviewed');

    document.isDirty = false;
    store.nextUpdateStatus = 'failed';
    emitWillSaveDocument(document);
    emitSaveDocument(document);
    await flushAsyncWork();
    expect(store.marks.has('focus.ts')).toBe(false);

    store.nextUpdateStatus = 'written';
    emitWindowState(true);
    await flushAsyncWork();
    await vi.advanceTimersByTimeAsync(0);
    await flushAsyncWork();

    expect(store.marks.get('focus.ts')).toEqual([
      expect.objectContaining({ startLine: 0, endLine: 0, state: 'reviewed' }),
    ]);
  });

  it('inherits a failed commit draft on the next edit and cancels the old retry', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    const store = new FakeStore();
    const sourceLines = ['alpha', 'beta', ''];
    const { document, editor, key } = prepareWorkspaceDocument('inherit.ts', sourceLines, true);
    setDiskText(sourceLines.join('\n'));
    const { controller } = createController(store);
    selectEditorLines(editor, 0);
    await controller.markState('question');

    document.isDirty = false;
    store.nextUpdateStatus = 'failed';
    emitWillSaveDocument(document);
    emitSaveDocument(document);
    await flushAsyncWork();
    expect(inspectController(controller).pendingCommitDrafts.has(key)).toBe(true);
    expect(inspectController(controller).drafts.has(key)).toBe(false);

    const nextLines = ['// newer', ...sourceLines];
    emitBufferChange(document, nextLines, {
      isDirty: true,
      contentChanges: [lineRange(0, 0, '// newer\n')],
    });
    await flushAsyncWork();
    expect(decorationLineRanges(editor, 'question')).toEqual([{ startLine: 1, endLine: 1 }]);

    selectEditorLines(editor, 0);
    await controller.markState('reviewed');

    setDiskText(nextLines.join('\n'));
    document.isDirty = false;
    store.nextUpdateStatus = 'written';
    emitWillSaveDocument(document);
    emitSaveDocument(document);
    await flushAsyncWork();

    const merged = store.marks.get('inherit.ts') ?? [];
    expect(merged.map((mark) => [mark.startLine, mark.endLine, mark.state])).toEqual([
      [0, 0, 'reviewed'],
      [1, 1, 'question'],
    ]);
    expect(inspectController(controller).pendingCommitDrafts.has(key)).toBe(false);

    await vi.advanceTimersByTimeAsync(3_000);
    await flushAsyncWork();
    expect(store.marks.get('inherit.ts')).toEqual(merged);
  });

  it('preserves a newer dirty draft when the in-flight commit succeeds', async () => {
    const store = new FakeStore();
    const sourceLines = ['alpha', 'beta', 'gamma', ''];
    const baselineMark = createLineMark('m1', 0, 0, sourceLines);
    store.marks.set('inflight-written.ts', [baselineMark]);
    const { document, editor, key } = prepareWorkspaceDocument(
      'inflight-written.ts',
      sourceLines,
      false,
    );
    setDiskText(sourceLines.join('\n'));
    const { controller } = createController(store);
    await controller.initialize();

    const firstDirty = ['// top', ...sourceLines];
    emitBufferChange(document, firstDirty, {
      isDirty: true,
      contentChanges: [lineRange(0, 0, '// top\n')],
    });
    await flushAsyncWork();
    selectEditorLines(editor, 0);
    await controller.markState('question');
    const firstSaved = firstDirty.join('\n');
    setDiskText(firstSaved);
    document.isDirty = false;

    let releaseUpdate: (() => void) | undefined;
    store.updateGate = new Promise<void>((resolve) => {
      releaseUpdate = resolve;
    });
    emitWillSaveDocument(document);
    emitSaveDocument(document);
    await flushAsyncWork();
    expect(store.updateCalls).toBe(1);
    expect(inspectController(controller).committingDraftKeys.has(key)).toBe(true);

    const secondDirty = ['// extra', ...firstDirty];
    emitBufferChange(document, secondDirty, {
      isDirty: true,
      contentChanges: [lineRange(0, 0, '// extra\n')],
    });
    await flushAsyncWork();
    expect(inspectController(controller).documentStates.get(key)).toBe('dirty');
    expect(decorationLineRanges(editor, 'question')).toEqual([{ startLine: 1, endLine: 1 }]);
    expect(decorationLineRanges(editor, 'reviewed')).toEqual([{ startLine: 2, endLine: 2 }]);

    store.nextUpdateStatus = 'written';
    releaseUpdate?.();
    await flushAsyncWork();

    expect(inspectController(controller).drafts.has(key)).toBe(true);
    expect(inspectController(controller).documentStates.get(key)).toBe('dirty');
    expect(decorationLineRanges(editor, 'question')).toEqual([{ startLine: 1, endLine: 1 }]);
    expect(decorationLineRanges(editor, 'reviewed')).toEqual([{ startLine: 2, endLine: 2 }]);
    expect(store.marks.get('inflight-written.ts')).toEqual([
      expect.objectContaining({ startLine: 0, endLine: 0, state: 'question' }),
      expect.objectContaining({ id: 'm1', startLine: 1, endLine: 1, state: 'reviewed' }),
    ]);
  });

  it('preserves a newer dirty draft when the in-flight commit fails and keeps the pending commit for discard', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    const store = new FakeStore();
    const sourceLines = ['alpha', 'beta', 'gamma', ''];
    const baselineMark = createLineMark('m1', 0, 0, sourceLines);
    store.marks.set('inflight-failed.ts', [baselineMark]);
    const { document, editor, key } = prepareWorkspaceDocument(
      'inflight-failed.ts',
      sourceLines,
      false,
    );
    setDiskText(sourceLines.join('\n'));
    const { controller } = createController(store);
    emitOpenTextDocument(document);
    await flushAsyncWork();

    const firstDirty = ['// top', ...sourceLines];
    emitBufferChange(document, firstDirty, {
      isDirty: true,
      contentChanges: [lineRange(0, 0, '// top\n')],
    });
    await flushAsyncWork();
    selectEditorLines(editor, 0);
    await controller.markState('question');
    const firstSaved = firstDirty.join('\n');
    setDiskText(firstSaved);
    document.isDirty = false;

    let releaseUpdate: (() => void) | undefined;
    store.updateGate = new Promise<void>((resolve) => {
      releaseUpdate = resolve;
    });
    store.nextUpdateStatus = 'failed';
    emitWillSaveDocument(document);
    emitSaveDocument(document);
    await flushAsyncWork();
    expect(store.updateCalls).toBe(1);

    const secondDirty = ['// extra', ...firstDirty];
    emitBufferChange(document, secondDirty, {
      isDirty: true,
      contentChanges: [lineRange(0, 0, '// extra\n')],
    });
    await flushAsyncWork();
    expect(inspectController(controller).documentStates.get(key)).toBe('dirty');
    expect(decorationLineRanges(editor, 'question')).toEqual([{ startLine: 1, endLine: 1 }]);
    expect(decorationLineRanges(editor, 'reviewed')).toEqual([{ startLine: 2, endLine: 2 }]);

    releaseUpdate?.();
    await flushAsyncWork();

    expect(inspectController(controller).drafts.has(key)).toBe(true);
    expect(inspectController(controller).pendingCommitDrafts.has(key)).toBe(true);
    expect(inspectController(controller).documentStates.get(key)).toBe('dirty');
    expect(decorationLineRanges(editor, 'question')).toEqual([{ startLine: 1, endLine: 1 }]);
    expect(decorationLineRanges(editor, 'reviewed')).toEqual([{ startLine: 2, endLine: 2 }]);

    store.updateGate = undefined;
    store.nextUpdateStatus = 'written';
    emitBufferChange(document, firstDirty, {
      isDirty: false,
      contentChanges: [
        {
          range: { start: { line: 0, character: 0 }, end: { line: 1, character: 0 } },
          text: '',
        },
      ],
    });
    await flushAsyncWork();

    expect(inspectController(controller).drafts.has(key)).toBe(false);
    expect(inspectController(controller).documentStates.get(key)).toBe('clean');
    expect(decorationLineRanges(editor, 'question')).toEqual([]);
    expect(decorationLineRanges(editor, 'reviewed')).toEqual([]);

    await vi.advanceTimersByTimeAsync(2_100);
    await flushAsyncWork();

    expect(store.marks.get('inflight-failed.ts')).toEqual([
      expect.objectContaining({ startLine: 0, endLine: 0, state: 'question' }),
      expect.objectContaining({ id: 'm1', startLine: 1, endLine: 1, state: 'reviewed' }),
    ]);
  });

  it('hands a saved draft over to an immediate retry when onDidSave never arrives', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    const store = new FakeStore();
    const sourceLines = ['alpha', 'beta', ''];
    const baselineMark = createLineMark('m1', 0, 0, sourceLines);
    store.marks.set('ttl-saved.ts', [baselineMark]);
    const { document, editor, key } = prepareWorkspaceDocument('ttl-saved.ts', sourceLines, false);
    setDiskText(sourceLines.join('\n'));
    const { controller } = createController(store);
    emitOpenTextDocument(document);
    await flushAsyncWork();
    await vi.advanceTimersByTimeAsync(60);
    await flushAsyncWork();
    store.updateCalls = 0;

    const dirtyLines = ['// top', ...sourceLines];
    emitBufferChange(document, dirtyLines, {
      isDirty: true,
      contentChanges: [lineRange(0, 0, '// top\n')],
    });
    await flushAsyncWork();
    selectEditorLines(editor, 0);
    await controller.markState('question');
    const savedText = dirtyLines.join('\n');
    setDiskText(savedText);
    document.isDirty = false;
    emitWillSaveDocument(document);
    emitChangeTextDocument({ document, contentChanges: [] });
    await flushAsyncWork();

    expect(inspectController(controller).pendingSaveAttempts.has(key)).toBe(true);
    expect(inspectController(controller).drafts.has(key)).toBe(true);
    expect(inspectController(controller).documentStates.get(key)).toBe('clean');
    expect(decorationLineRanges(editor, 'question')).toEqual([]);
    expect(decorationLineRanges(editor, 'reviewed')).toEqual([]);

    await vi.advanceTimersByTimeAsync(5_000);
    await flushAsyncWork();
    expect(inspectController(controller).drafts.has(key)).toBe(false);
    expect(inspectController(controller).pendingCommitDrafts.has(key)).toBe(true);
    await vi.advanceTimersByTimeAsync(1);
    await flushAsyncWork();

    expect(inspectController(controller).drafts.has(key)).toBe(false);
    expect(inspectController(controller).pendingSaveAttempts.has(key)).toBe(false);
    const merged = store.marks.get('ttl-saved.ts') ?? [];
    expect(merged.map((mark) => [mark.startLine, mark.endLine, mark.state])).toEqual([
      [0, 0, 'question'],
      [1, 1, 'reviewed'],
    ]);
    expect(merged.find((mark) => mark.state === 'reviewed')?.id).toBe('m1');
    expect(merged.find((mark) => mark.state === 'reviewed')?.textHash).toBe(
      baselineMark.textHash,
    );
  });

  it('keeps the draft when a save attempt times out while the document stays dirty', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    const store = new FakeStore();
    const sourceLines = ['alpha', 'beta', ''];
    const baselineMark = createLineMark('m1', 0, 0, sourceLines);
    store.marks.set('ttl-dirty.ts', [baselineMark]);
    store.trackedPaths.add('ttl-dirty.ts');
    const { document, editor, key } = prepareWorkspaceDocument('ttl-dirty.ts', sourceLines, false);
    setDiskText(sourceLines.join('\n'));
    const { controller } = createController(store);
    emitOpenTextDocument(document);
    await flushAsyncWork();
    await vi.advanceTimersByTimeAsync(60);
    await flushAsyncWork();
    store.updateCalls = 0;

    const dirtyLines = ['// top', ...sourceLines];
    emitBufferChange(document, dirtyLines, {
      isDirty: true,
      contentChanges: [lineRange(0, 0, '// top\n')],
    });
    await flushAsyncWork();
    selectEditorLines(editor, 0);
    await controller.markState('question');
    expect(store.updateCalls).toBe(0);

    emitWillSaveDocument(document);
    await flushAsyncWork();
    expect(inspectController(controller).pendingSaveAttempts.has(key)).toBe(true);

    await vi.advanceTimersByTimeAsync(5_000);
    await flushAsyncWork();
    await vi.advanceTimersByTimeAsync(60);
    await flushAsyncWork();

    expect(inspectController(controller).pendingSaveAttempts.has(key)).toBe(false);
    expect(inspectController(controller).drafts.has(key)).toBe(true);
    expect(inspectController(controller).documentStates.get(key)).toBe('dirty');
    expect(decorationLineRanges(editor, 'question')).toEqual([{ startLine: 0, endLine: 0 }]);
    expect(decorationLineRanges(editor, 'reviewed')).toEqual([{ startLine: 1, endLine: 1 }]);
    expect(store.marks.get('ttl-dirty.ts')).toEqual([baselineMark]);
    expect(store.updateCalls).toBe(0);
  });

  it('schedules clean validation after onDidSave without a draft and skips it when dirty', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    const store = new FakeStore();
    const sourceLines = ['alpha', 'beta', ''];
    const staleMark: Mark = {
      id: 'stale',
      startLine: 0,
      endLine: 0,
      state: 'reviewed',
      textHash: hashMarkedLines(['different'], 0, 0),
      markedAt: '2026-12-27T10:00:00.000Z',
    };
    store.marks.set('nodraft.ts', [staleMark]);
    const { document, key } = prepareWorkspaceDocument('nodraft.ts', sourceLines, false);
    setDiskText(sourceLines.join('\n'));
    const { controller } = createController(store);

    emitSaveDocument(document);
    await flushAsyncWork();
    expect(inspectController(controller).drafts.has(key)).toBe(false);
    await vi.advanceTimersByTimeAsync(60);
    await flushAsyncWork();
    expect(store.marks.has('nodraft.ts')).toBe(false);

    store.marks.set('nodraft.ts', [staleMark]);
    emitSaveDocument(document);
    await flushAsyncWork();
    document.isDirty = true;
    await vi.advanceTimersByTimeAsync(60);
    await flushAsyncWork();
    expect(store.marks.get('nodraft.ts')).toEqual([staleMark]);
  });

  it('keeps the pending commit entry when a rename happens while the retry reads the old path', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    const store = new FakeStore();
    const sourceLines = ['alpha', 'beta', ''];
    const baselineMark = createLineMark('m1', 0, 0, sourceLines);
    store.marks.set('retry-old.ts', [baselineMark]);
    const { folder, document, editor, key } = prepareWorkspaceDocument(
      'retry-old.ts',
      sourceLines,
      false,
    );
    setDiskText(sourceLines.join('\n'));
    const { controller } = createController(store);
    await controller.initialize();

    const dirtyLines = ['// top', ...sourceLines];
    emitBufferChange(document, dirtyLines, {
      isDirty: true,
      contentChanges: [lineRange(0, 0, '// top\n')],
    });
    await flushAsyncWork();
    selectEditorLines(editor, 0);
    await controller.markState('question');
    const savedText = dirtyLines.join('\n');
    setDiskText(savedText);
    document.isDirty = false;
    store.nextUpdateStatus = 'failed';
    emitWillSaveDocument(document);
    emitSaveDocument(document);
    await flushAsyncWork();
    expect(inspectController(controller).pendingCommitDrafts.has(key)).toBe(true);

    const oldUri = createUri(path.join(ROOT, 'retry-old.ts'));
    const newRelative = 'retry-new.ts';
    const newUri = createUri(path.join(ROOT, newRelative));
    const newKey = newUri.toString();
    const requestedUris: string[] = [];
    let releaseOldRead: (() => void) | undefined;
    const oldReadGate = new Promise<void>((resolve) => {
      releaseOldRead = resolve;
    });
    vscodeMockState.readFile = async (uri: { toString(): string }) => {
      requestedUris.push(uri.toString());
      if (uri.toString() === oldUri.toString()) {
        await oldReadGate;
        const error = new Error('not found') as Error & { code: string };
        error.code = 'FileNotFound';
        throw error;
      }
      return new TextEncoder().encode(savedText);
    };

    store.nextUpdateStatus = 'written';
    await vi.advanceTimersByTimeAsync(2_000);
    await flushAsyncWork();
    expect(requestedUris[0]).toBe(oldUri.toString());

    const pendingMap = inspectController(controller).pendingCommitDrafts;
    const entry = pendingMap.get(key);
    expect(entry).toBeDefined();
    if (!entry) {
      throw new Error('expected pending commit entry');
    }
    store.marks.set(newRelative, store.marks.get('retry-old.ts') ?? []);
    store.marks.delete('retry-old.ts');
    pendingMap.delete(key);
    entry.key = newKey;
    entry.target = { folder, relativePath: newRelative };
    pendingMap.set(newKey, entry);

    releaseOldRead?.();
    await flushAsyncWork();

    expect(requestedUris).toContain(newUri.toString());
    expect(requestedUris.indexOf(oldUri.toString())).toBeLessThan(
      requestedUris.indexOf(newUri.toString()),
    );
    expect(pendingMap.has(newKey)).toBe(false);
    expect(store.marks.has('retry-old.ts')).toBe(false);
    const merged = store.marks.get(newRelative) ?? [];
    expect(merged.map((mark) => [mark.startLine, mark.endLine, mark.state])).toEqual([
      [0, 0, 'question'],
      [1, 1, 'reviewed'],
    ]);
  });

  it('migrates a dirty draft when an open dirty file is renamed in the IDE', async () => {
    const store = new FakeStore();
    const folder = createFolder();
    const sourceLines = ['l0', 'l1', 'l2', 'l3', 'l4', 'l5', ''];
    const m1 = createLineMark('m1', 1, 1, sourceLines, 'reviewed');
    const m2 = createLineMark('m2', 3, 3, sourceLines, 'question');
    store.marks.set('rn.ts', [m1, m2]);
    const oldDoc = createMutableDocument(createUri(path.join(ROOT, 'rn.ts')), sourceLines, false);
    const oldEditor = createEditor(oldDoc);
    vscodeMockState.workspaceFolders = [folder];
    vscodeMockState.textDocuments = [oldDoc];
    vscodeMockState.activeTextEditor = oldEditor;
    vscodeMockState.visibleTextEditors = [oldEditor];
    vscodeMockState.findWorkspaceFolder = (uri: { fsPath: string }) =>
      uri.fsPath.startsWith(ROOT) ? folder : undefined;
    setDiskTextByPath({ 'rn.ts': sourceLines.join('\n'), 'rn-new.ts': sourceLines.join('\n') });
    const { controller } = createController(store);
    emitOpenTextDocument(oldDoc);
    await flushAsyncWork();

    const dirtyLines = ['// a', '// b', ...sourceLines];
    emitBufferChange(oldDoc, dirtyLines, {
      isDirty: true,
      contentChanges: [lineRange(0, 0, '// a\n// b\n')],
    });
    await flushAsyncWork();
    selectEditorLines(oldEditor, 6);
    await controller.markState('question');
    const oldKey = oldDoc.uri.toString();

    const newDoc = createMutableDocument(
      createUri(path.join(ROOT, 'rn-new.ts')),
      sourceLines,
      false,
    );
    const newEditor = createEditor(newDoc);
    const newKey = newDoc.uri.toString();
    vscodeMockState.textDocuments = [oldDoc, newDoc];
    vscodeMockState.visibleTextEditors = [newEditor];

    emitOpenTextDocument(newDoc);
    await flushAsyncWork();
    emitBufferChange(newDoc, dirtyLines, { isDirty: true, contentChanges: [] });
    await flushAsyncWork();

    emitRenameFiles({ files: [{ oldUri: oldDoc.uri, newUri: newDoc.uri }] });
    emitCloseTextDocument(oldDoc);
    vscodeMockState.textDocuments = [newDoc];
    await flushAsyncWork();

    expect(inspectController(controller).drafts.has(oldKey)).toBe(false);
    expect(inspectController(controller).drafts.has(newKey)).toBe(true);

    const savedText = dirtyLines.join('\n');
    setDiskTextByPath({ 'rn-new.ts': savedText });
    newDoc.isDirty = false;
    emitWillSaveDocument(newDoc);
    emitSaveDocument(newDoc);
    await flushAsyncWork();

    expect(store.marks.has('rn.ts')).toBe(false);
    const merged = store.marks.get('rn-new.ts') ?? [];
    expect(merged.map((mark) => [mark.startLine, mark.endLine, mark.state])).toEqual([
      [3, 3, 'reviewed'],
      [5, 5, 'question'],
      [6, 6, 'question'],
    ]);
    expect(merged[0]?.id).toBe('m1');
    expect(merged[1]?.id).toBe('m2');
    expect(merged[2]?.id).not.toBe('m1');
    expect(merged[2]?.id).not.toBe('m2');
    expect(inspectController(controller).drafts.has(newKey)).toBe(false);
  });

  it('migrates a dirty draft when the old document closes before the rename event', async () => {
    const store = new FakeStore();
    const folder = createFolder();
    const sourceLines = ['l0', 'l1', 'l2', 'l3', 'l4', 'l5', ''];
    const m1 = createLineMark('m1', 1, 1, sourceLines, 'reviewed');
    const m2 = createLineMark('m2', 3, 3, sourceLines, 'question');
    store.marks.set('rn.ts', [m1, m2]);
    const oldDoc = createMutableDocument(createUri(path.join(ROOT, 'rn.ts')), sourceLines, false);
    const oldEditor = createEditor(oldDoc);
    vscodeMockState.workspaceFolders = [folder];
    vscodeMockState.textDocuments = [oldDoc];
    vscodeMockState.activeTextEditor = oldEditor;
    vscodeMockState.visibleTextEditors = [oldEditor];
    vscodeMockState.findWorkspaceFolder = (uri: { fsPath: string }) =>
      uri.fsPath.startsWith(ROOT) ? folder : undefined;
    setDiskTextByPath({ 'rn.ts': sourceLines.join('\n'), 'rn-new.ts': sourceLines.join('\n') });
    const { controller } = createController(store);
    emitOpenTextDocument(oldDoc);
    await flushAsyncWork();

    const dirtyLines = ['// a', '// b', ...sourceLines];
    emitBufferChange(oldDoc, dirtyLines, {
      isDirty: true,
      contentChanges: [lineRange(0, 0, '// a\n// b\n')],
    });
    await flushAsyncWork();
    selectEditorLines(oldEditor, 6);
    await controller.markState('question');
    const oldKey = oldDoc.uri.toString();

    emitCloseTextDocument(oldDoc);
    expect(inspectController(controller).drafts.has(oldKey)).toBe(false);
    expect(inspectController(controller).recentlyClosedDrafts.has(oldKey)).toBe(true);

    const newDoc = createMutableDocument(
      createUri(path.join(ROOT, 'rn-new.ts')),
      dirtyLines,
      true,
    );
    const newEditor = createEditor(newDoc);
    vscodeMockState.textDocuments = [newDoc];
    vscodeMockState.visibleTextEditors = [newEditor];
    emitOpenTextDocument(newDoc);
    await flushAsyncWork();
    emitRenameFiles({ files: [{ oldUri: oldDoc.uri, newUri: newDoc.uri }] });
    await flushAsyncWork();

    expect(inspectController(controller).recentlyClosedDrafts.has(oldKey)).toBe(false);

    const savedText = dirtyLines.join('\n');
    setDiskTextByPath({ 'rn-new.ts': savedText });
    newDoc.isDirty = false;
    emitWillSaveDocument(newDoc);
    emitSaveDocument(newDoc);
    await flushAsyncWork();

    expect(store.marks.has('rn.ts')).toBe(false);
    const merged = store.marks.get('rn-new.ts') ?? [];
    expect(merged.map((mark) => [mark.startLine, mark.endLine, mark.state])).toEqual([
      [3, 3, 'reviewed'],
      [5, 5, 'question'],
      [6, 6, 'question'],
    ]);
    expect(merged[0]?.id).toBe('m1');
    expect(merged[1]?.id).toBe('m2');
  });

  it('does not restore a closed draft when the same file is reopened without a rename', async () => {
    const store = new FakeStore();
    const sourceLines = ['alpha', 'beta', ''];
    const baselineMark = createLineMark('m1', 0, 0, sourceLines);
    store.marks.set('reopen.ts', [baselineMark]);
    const { document, editor, key } = prepareWorkspaceDocument('reopen.ts', sourceLines, false);
    setDiskText(sourceLines.join('\n'));
    const { controller } = createController(store);
    emitOpenTextDocument(document);
    await flushAsyncWork();

    const dirtyLines = ['// top', ...sourceLines];
    emitBufferChange(document, dirtyLines, {
      isDirty: true,
      contentChanges: [lineRange(0, 0, '// top\n')],
    });
    await flushAsyncWork();
    selectEditorLines(editor, 0);
    await controller.markState('question');
    expect(inspectController(controller).drafts.has(key)).toBe(true);

    emitCloseTextDocument(document);
    expect(inspectController(controller).drafts.has(key)).toBe(false);
    expect(inspectController(controller).recentlyClosedDrafts.has(key)).toBe(true);

    const reopened = createMutableDocument(
      createUri(path.join(ROOT, 'reopen.ts')),
      dirtyLines,
      true,
    );
    const reopenedEditor = createEditor(reopened);
    vscodeMockState.textDocuments = [reopened];
    vscodeMockState.activeTextEditor = reopenedEditor;
    vscodeMockState.visibleTextEditors = [reopenedEditor];
    emitOpenTextDocument(reopened);
    await flushAsyncWork();

    expect(decorationLineRanges(reopenedEditor, 'reviewed')).toEqual([
      { startLine: 1, endLine: 1 },
    ]);
    expect(decorationLineRanges(reopenedEditor, 'question')).toEqual([]);
  });

  it('migrates drafts and persisted marks for a directory rename using path prefixes', async () => {
    const store = new FakeStore();
    const folder = createFolder();
    const aSource = ['a0', 'a1', 'a2', ''];
    const aBaseline = createLineMark('a1-mark', 0, 0, aSource);
    const bMark = createLineMark('b-mark', 0, 0, ['b0', 'b1', '']);
    const siblingMark = createLineMark('sibling-mark', 0, 0, ['s0', '']);
    store.marks.set('src/a.ts', [aBaseline]);
    store.marks.set('src/b.ts', [bMark]);
    store.marks.set('src2/a.ts', [siblingMark]);
    const oldDoc = createMutableDocument(
      createUri(path.join(ROOT, 'src', 'a.ts')),
      aSource,
      false,
    );
    const oldEditor = createEditor(oldDoc);
    vscodeMockState.workspaceFolders = [folder];
    vscodeMockState.textDocuments = [oldDoc];
    vscodeMockState.activeTextEditor = oldEditor;
    vscodeMockState.visibleTextEditors = [oldEditor];
    vscodeMockState.findWorkspaceFolder = (uri: { fsPath: string }) =>
      uri.fsPath.startsWith(ROOT) ? folder : undefined;
    setDiskTextByPath({ 'src/a.ts': aSource.join('\n'), 'src-new/a.ts': aSource.join('\n') });
    const { controller } = createController(store);
    emitOpenTextDocument(oldDoc);
    await flushAsyncWork();

    const dirtyLines = ['// top', ...aSource];
    emitBufferChange(oldDoc, dirtyLines, {
      isDirty: true,
      contentChanges: [lineRange(0, 0, '// top\n')],
    });
    await flushAsyncWork();
    selectEditorLines(oldEditor, 0);
    await controller.markState('question');

    const newDoc = createMutableDocument(
      createUri(path.join(ROOT, 'src-new', 'a.ts')),
      dirtyLines,
      true,
    );
    const newEditor = createEditor(newDoc);
    vscodeMockState.textDocuments = [oldDoc, newDoc];
    vscodeMockState.visibleTextEditors = [newEditor];
    emitRenameFiles({
      files: [
        {
          oldUri: createUri(path.join(ROOT, 'src')),
          newUri: createUri(path.join(ROOT, 'src-new')),
        },
      ],
    });
    emitCloseTextDocument(oldDoc);
    vscodeMockState.textDocuments = [newDoc];
    await flushAsyncWork();

    const savedText = dirtyLines.join('\n');
    setDiskTextByPath({ 'src-new/a.ts': savedText });
    newDoc.isDirty = false;
    emitWillSaveDocument(newDoc);
    emitSaveDocument(newDoc);
    await flushAsyncWork();

    expect(store.marks.has('src/a.ts')).toBe(false);
    expect(store.marks.has('src/b.ts')).toBe(false);
    expect(store.marks.get('src-new/b.ts')).toEqual([bMark]);
    expect(store.marks.get('src2/a.ts')).toEqual([siblingMark]);
    const merged = store.marks.get('src-new/a.ts') ?? [];
    expect(merged.map((mark) => [mark.startLine, mark.endLine, mark.state])).toEqual([
      [0, 0, 'question'],
      [1, 1, 'reviewed'],
    ]);
    expect(merged[1]?.id).toBe('a1-mark');
  });

  it('keeps the migrated draft when store rename finishes after the old document closes', async () => {
    const store = new FakeStore();
    const folder = createFolder();
    const sourceLines = ['alpha', 'beta', ''];
    const baselineMark = createLineMark('m1', 0, 0, sourceLines);
    store.marks.set('slow-old.ts', [baselineMark]);
    const oldDoc = createMutableDocument(
      createUri(path.join(ROOT, 'slow-old.ts')),
      sourceLines,
      false,
    );
    const oldEditor = createEditor(oldDoc);
    vscodeMockState.workspaceFolders = [folder];
    vscodeMockState.textDocuments = [oldDoc];
    vscodeMockState.activeTextEditor = oldEditor;
    vscodeMockState.visibleTextEditors = [oldEditor];
    vscodeMockState.findWorkspaceFolder = (uri: { fsPath: string }) =>
      uri.fsPath.startsWith(ROOT) ? folder : undefined;
    setDiskTextByPath({
      'slow-old.ts': sourceLines.join('\n'),
      'slow-new.ts': sourceLines.join('\n'),
    });
    const { controller } = createController(store);
    emitOpenTextDocument(oldDoc);
    await flushAsyncWork();

    const dirtyLines = ['// top', ...sourceLines];
    emitBufferChange(oldDoc, dirtyLines, {
      isDirty: true,
      contentChanges: [lineRange(0, 0, '// top\n')],
    });
    await flushAsyncWork();
    selectEditorLines(oldEditor, 0);
    await controller.markState('question');

    const newDoc = createMutableDocument(
      createUri(path.join(ROOT, 'slow-new.ts')),
      dirtyLines,
      true,
    );
    const newEditor = createEditor(newDoc);
    const newKey = newDoc.uri.toString();
    vscodeMockState.textDocuments = [oldDoc, newDoc];
    vscodeMockState.visibleTextEditors = [newEditor];
    let releaseRename: (() => void) | undefined;
    store.renameGate = new Promise<void>((resolve) => {
      releaseRename = resolve;
    });

    emitRenameFiles({ files: [{ oldUri: oldDoc.uri, newUri: newDoc.uri }] });
    emitCloseTextDocument(oldDoc);
    vscodeMockState.textDocuments = [newDoc];
    await flushAsyncWork();
    expect(inspectController(controller).drafts.has(newKey)).toBe(true);
    expect(store.marks.has('slow-old.ts')).toBe(true);

    releaseRename?.();
    await flushAsyncWork();
    const savedText = dirtyLines.join('\n');
    setDiskTextByPath({ 'slow-new.ts': savedText });
    newDoc.isDirty = false;
    emitWillSaveDocument(newDoc);
    emitSaveDocument(newDoc);
    await flushAsyncWork();

    expect(store.marks.has('slow-old.ts')).toBe(false);
    const merged = store.marks.get('slow-new.ts') ?? [];
    expect(merged.map((mark) => [mark.startLine, mark.endLine, mark.state])).toEqual([
      [0, 0, 'question'],
      [1, 1, 'reviewed'],
    ]);
    expect(merged[1]?.id).toBe('m1');
  });

  it('migrates a pending commit entry when the file is renamed', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    const store = new FakeStore();
    const folder = createFolder();
    const sourceLines = ['alpha', 'beta', ''];
    const baselineMark = createLineMark('m1', 0, 0, sourceLines);
    store.marks.set('pending-old.ts', [baselineMark]);
    const oldDoc = createMutableDocument(
      createUri(path.join(ROOT, 'pending-old.ts')),
      sourceLines,
      false,
    );
    const oldEditor = createEditor(oldDoc);
    vscodeMockState.workspaceFolders = [folder];
    vscodeMockState.textDocuments = [oldDoc];
    vscodeMockState.activeTextEditor = oldEditor;
    vscodeMockState.visibleTextEditors = [oldEditor];
    vscodeMockState.findWorkspaceFolder = (uri: { fsPath: string }) =>
      uri.fsPath.startsWith(ROOT) ? folder : undefined;
    setDiskTextByPath({ 'pending-old.ts': sourceLines.join('\n') });
    const { controller } = createController(store);
    emitOpenTextDocument(oldDoc);
    await flushAsyncWork();

    const dirtyLines = ['// top', ...sourceLines];
    emitBufferChange(oldDoc, dirtyLines, {
      isDirty: true,
      contentChanges: [lineRange(0, 0, '// top\n')],
    });
    await flushAsyncWork();
    selectEditorLines(oldEditor, 0);
    await controller.markState('question');
    const savedText = dirtyLines.join('\n');
    setDiskTextByPath({ 'pending-old.ts': savedText });
    oldDoc.isDirty = false;
    store.nextUpdateStatus = 'failed';
    emitWillSaveDocument(oldDoc);
    emitSaveDocument(oldDoc);
    await flushAsyncWork();
    const oldKey = oldDoc.uri.toString();
    const newUri = createUri(path.join(ROOT, 'pending-new.ts'));
    const newKey = newUri.toString();
    expect(inspectController(controller).pendingCommitDrafts.has(oldKey)).toBe(true);

    setDiskTextByPath({ 'pending-new.ts': savedText });
    store.nextUpdateStatus = 'written';
    emitRenameFiles({ files: [{ oldUri: oldDoc.uri, newUri }] });
    await flushAsyncWork();

    expect(inspectController(controller).pendingCommitDrafts.has(oldKey)).toBe(false);
    expect(inspectController(controller).pendingCommitDrafts.has(newKey)).toBe(true);
    expect(store.marks.has('pending-old.ts')).toBe(false);
    expect(store.marks.get('pending-new.ts')).toEqual([baselineMark]);

    await vi.advanceTimersByTimeAsync(2_000);
    await flushAsyncWork();

    const merged = store.marks.get('pending-new.ts') ?? [];
    expect(merged.map((mark) => [mark.startLine, mark.endLine, mark.state])).toEqual([
      [0, 0, 'question'],
      [1, 1, 'reviewed'],
    ]);
    expect(merged[1]?.id).toBe('m1');
  });
});
