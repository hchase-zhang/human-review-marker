import * as path from 'node:path';
import type * as vscode from 'vscode';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import { ReviewMarkerController } from '../src/controller';
import { hashMarkedLines } from '../src/core/hash';
import type { MarksTransactionStatus } from '../src/core/marks-persistence';
import type { Mark } from '../src/core/types';
import type { MarkStore } from '../src/store';
import {
  emitChangeTextDocument,
  emitSaveDocument,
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
    if (this.nextUpdateStatus === 'failed') {
      return 'failed';
    }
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

    emitSaveDocument(document);
    await flushAsyncWork();
    expect(store.updateCalls).toBe(0);

    document.isDirty = false;
    emitSaveDocument(document);
    await flushAsyncWork();

    expect(store.updateCalls).toBe(1);
    expect(store.marks.get('sample.ts')).toEqual([
      expect.objectContaining({ startLine: 0, endLine: 0, state: 'reviewed' }),
    ]);
  });

  it('keeps the draft after a failed marks write and commits it on the next save', async () => {
    const store = new FakeStore();
    const { document, outputLines } = await prepareDirtyDraft(store);

    document.isDirty = false;
    store.nextUpdateStatus = 'failed';
    emitSaveDocument(document);
    await flushAsyncWork();

    expect(store.updateCalls).toBe(1);
    expect(store.marks.has('sample.ts')).toBe(false);
    expect(outputLines.join('\n')).toContain('Failed to commit mark draft');

    store.nextUpdateStatus = 'written';
    emitSaveDocument(document);
    await flushAsyncWork();

    expect(store.updateCalls).toBe(2);
    expect(store.marks.get('sample.ts')).toEqual([
      expect.objectContaining({ startLine: 0, endLine: 0, state: 'reviewed' }),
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
});
