import * as path from 'node:path';

type Listener<T> = (event: T) => unknown;

interface MockEvent<T> {
  listen(listener: Listener<T>): { dispose(): void };
  emit(event: T): void;
  clear(): void;
}

function createMockEvent<T>(): MockEvent<T> {
  const listeners = new Set<Listener<T>>();
  return {
    listen(listener) {
      listeners.add(listener);
      return {
        dispose() {
          listeners.delete(listener);
        },
      };
    },
    emit(event) {
      for (const listener of [...listeners]) {
        listener(event);
      }
    },
    clear() {
      listeners.clear();
    },
  };
}

const noopEvent = (_listener: Listener<unknown>) => ({ dispose() {} });

const events = {
  windowState: createMockEvent<{ focused: boolean }>(),
  saveTextDocument: createMockEvent<unknown>(),
  willSaveTextDocument: createMockEvent<unknown>(),
  changeTextDocument: createMockEvent<unknown>(),
  changeConfiguration: createMockEvent<unknown>(),
  openTextDocument: createMockEvent<unknown>(),
  closeTextDocument: createMockEvent<unknown>(),
  renameFiles: createMockEvent<unknown>(),
  deleteFiles: createMockEvent<unknown>(),
  changeWorkspaceFolders: createMockEvent<unknown>(),
  changeActiveTextEditor: createMockEvent<unknown>(),
  changeVisibleTextEditors: createMockEvent<unknown>(),
};

export const vscodeMockState = {
  workspaceFolders: [] as any[],
  textDocuments: [] as any[],
  visibleTextEditors: [] as any[],
  activeTextEditor: undefined as any,
  warnings: [] as string[],
  readFile: async (_uri: any): Promise<Uint8Array> => new Uint8Array(),
  stat: async (_uri: any): Promise<{ type: number }> => ({ type: 1 }),
  findWorkspaceFolder: (_uri: any): any => undefined,
};

export function resetVscodeMock(): void {
  for (const event of Object.values(events)) {
    event.clear();
  }
  vscodeMockState.workspaceFolders = [];
  vscodeMockState.textDocuments = [];
  vscodeMockState.visibleTextEditors = [];
  vscodeMockState.activeTextEditor = undefined;
  vscodeMockState.warnings = [];
  vscodeMockState.readFile = async () => new Uint8Array();
  vscodeMockState.stat = async () => ({ type: 1 });
  vscodeMockState.findWorkspaceFolder = () => undefined;
}

export function emitWindowState(focused: boolean): void {
  events.windowState.emit({ focused });
}

export function emitSaveDocument(document: unknown): void {
  events.saveTextDocument.emit(document);
}

export function emitWillSaveDocument(document: unknown): void {
  events.willSaveTextDocument.emit({ document });
}

export function emitChangeTextDocument(event: unknown): void {
  events.changeTextDocument.emit(event);
}

export function emitOpenTextDocument(document: unknown): void {
  events.openTextDocument.emit(document);
}

export function emitCloseTextDocument(document: unknown): void {
  events.closeTextDocument.emit(document);
}

export function emitRenameFiles(event: unknown): void {
  events.renameFiles.emit(event);
}

export const TextDocumentChangeReason = {
  Undo: 1,
  Redo: 2,
} as const;

export class RelativePattern {
  constructor(
    public readonly base: unknown,
    public readonly pattern: string,
  ) {}
}

export class Range {
  constructor(
    public readonly startLine: number,
    public readonly startCharacter: number,
    public readonly endLine: number,
    public readonly endCharacter: number,
  ) {}
}

export class MarkdownString {
  constructor(public value = '') {}
}

export const FileType = {
  Unknown: 0,
  File: 1,
  Directory: 2,
  SymbolicLink: 64,
};

export const OverviewRulerLane = {
  Left: 1,
  Center: 2,
  Right: 4,
  Full: 7,
};

function createFileUri(fsPath: string) {
  return {
    scheme: 'file',
    fsPath,
    path: fsPath,
    toString: () => `file://${fsPath}`,
  };
}

export const Uri = {
  joinPath(base: { fsPath: string }, ...segments: string[]) {
    return createFileUri(path.join(base.fsPath, ...segments));
  },
  file(fsPath: string) {
    return createFileUri(fsPath);
  },
  parse(value: string) {
    const fsPath = value.startsWith('file://') ? value.slice('file://'.length) : value;
    return createFileUri(fsPath);
  },
};

export const window = {
  get activeTextEditor() {
    return vscodeMockState.activeTextEditor;
  },
  get visibleTextEditors() {
    return vscodeMockState.visibleTextEditors;
  },
  createTextEditorDecorationType(_options: unknown) {
    return { dispose() {} };
  },
  showWarningMessage(message: string) {
    vscodeMockState.warnings.push(message);
    return Promise.resolve(undefined);
  },
  onDidChangeActiveTextEditor: (listener: Listener<unknown>) =>
    events.changeActiveTextEditor.listen(listener),
  onDidChangeVisibleTextEditors: (listener: Listener<unknown>) =>
    events.changeVisibleTextEditors.listen(listener),
  onDidChangeWindowState: (listener: Listener<{ focused: boolean }>) =>
    events.windowState.listen(listener),
};

export const workspace = {
  get workspaceFolders() {
    return vscodeMockState.workspaceFolders;
  },
  get textDocuments() {
    return vscodeMockState.textDocuments;
  },
  fs: {
    readFile: (uri: unknown) => vscodeMockState.readFile(uri),
    stat: (uri: unknown) => vscodeMockState.stat(uri),
  },
  createFileSystemWatcher(_pattern: unknown) {
    return {
      onDidCreate: noopEvent,
      onDidChange: noopEvent,
      onDidDelete: noopEvent,
      dispose() {},
    };
  },
  getConfiguration(_section: string) {
    return {
      get: (_key: string, fallback: unknown) => fallback,
    };
  },
  getWorkspaceFolder(uri: unknown) {
    return vscodeMockState.findWorkspaceFolder(uri);
  },
  onDidChangeConfiguration: (listener: Listener<unknown>) =>
    events.changeConfiguration.listen(listener),
  onDidOpenTextDocument: (listener: Listener<unknown>) =>
    events.openTextDocument.listen(listener),
  onDidCloseTextDocument: (listener: Listener<unknown>) =>
    events.closeTextDocument.listen(listener),
  onDidChangeTextDocument: (listener: Listener<unknown>) =>
    events.changeTextDocument.listen(listener),
  onWillSaveTextDocument: (listener: Listener<unknown>) =>
    events.willSaveTextDocument.listen(listener),
  onDidSaveTextDocument: (listener: Listener<unknown>) =>
    events.saveTextDocument.listen(listener),
  onDidRenameFiles: (listener: Listener<unknown>) => events.renameFiles.listen(listener),
  onDidDeleteFiles: (listener: Listener<unknown>) => events.deleteFiles.listen(listener),
  onDidChangeWorkspaceFolders: (listener: Listener<unknown>) =>
    events.changeWorkspaceFolders.listen(listener),
};
