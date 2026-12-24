import { TextDecoder, TextEncoder } from 'node:util';
import * as vscode from 'vscode';
import { createEmptyMarksFile, parseMarksFile, serializeMarksFile } from './core/schema';
import { MARKS_DIRECTORY, MARKS_FILE_RELATIVE_PATH } from './core/types';
import type { Mark, MarksFile } from './core/types';
import { isFileNotFound, workspaceRelativePath } from './paths';

const SAVE_DEBOUNCE_MS = 150;

/**
 * Per-folder persistence state:
 *
 * - Read lifecycle: `loaded === false` -> one shared `loading` promise created
 *   by ensureFolderLoaded() -> readEntry() reads the marks file -> `loaded = true`.
 * - Write lifecycle: setMarks() marks the entry `dirty` and starts a debounced
 *   `saveTimer`; flushEntry() serializes writes through `writeChain`, clearing
 *   `dirty` before each queued write.
 * - Removal: removeFolders() marks the entry `disposed`, cancels the timer and
 *   drops it from the map; queued writes become no-ops.
 */
interface FolderEntry {
  folder: vscode.WorkspaceFolder;
  fileUri: vscode.Uri;
  data: MarksFile;
  loaded: boolean;
  loading: Promise<void> | undefined;
  dirty: boolean;
  saveTimer: NodeJS.Timeout | undefined;
  writeChain: Promise<void>;
  disposed: boolean;
}

/**
 * Owns the per-workspace-folder marks files:
 *   <workspaceFolder>/.human-review-marker/marks.json
 *
 * Marks are local only. No network, no git integration.
 */
export class MarkStore implements vscode.Disposable {
  private readonly entries = new Map<string, FolderEntry>();

  constructor(private readonly output: vscode.OutputChannel) {}

  async loadInitialFolders(): Promise<void> {
    const folders = vscode.workspace.workspaceFolders ?? [];
    await Promise.all(folders.map((folder) => this.ensureFolderLoaded(folder)));
  }

  async ensureFolderLoaded(folder: vscode.WorkspaceFolder): Promise<void> {
    const entry = this.getOrCreateEntry(folder);
    if (entry.loaded) {
      return;
    }
    if (!entry.loading) {
      entry.loading = this.readEntry(entry).finally(() => {
        entry.loaded = true;
        entry.loading = undefined;
      });
    }
    await entry.loading;
  }

  isFolderLoaded(folder: vscode.WorkspaceFolder): boolean {
    const entry = this.entries.get(folder.uri.toString());
    return entry?.loaded === true;
  }

  getMarks(folder: vscode.WorkspaceFolder, relativePath: string): readonly Mark[] {
    const entry = this.findLoadedEntry(folder);
    if (!entry) {
      return [];
    }
    return entry.data.files[relativePath]?.marks ?? [];
  }

  /**
   * Replace the marks for a file. An empty array deletes the file entry.
   * Returns true when data was changed.
   */
  setMarks(folder: vscode.WorkspaceFolder, relativePath: string, marks: readonly Mark[]): boolean {
    const entry = this.findLoadedEntry(folder);
    if (!entry) {
      return false;
    }
    const existing = entry.data.files[relativePath];
    if (marks.length === 0) {
      if (!existing) {
        return false;
      }
      delete entry.data.files[relativePath];
    } else {
      entry.data.files[relativePath] = { marks: marks.map((mark) => ({ ...mark })) };
    }
    this.scheduleSave(entry);
    return true;
  }

  removeFolders(folders: readonly vscode.WorkspaceFolder[]): void {
    for (const folder of folders) {
      const key = folder.uri.toString();
      const entry = this.entries.get(key);
      if (!entry) {
        continue;
      }
      entry.disposed = true;
      if (entry.saveTimer) {
        clearTimeout(entry.saveTimer);
        entry.saveTimer = undefined;
      }
      this.entries.delete(key);
    }
  }

  renameFiles(files: readonly { oldUri: vscode.Uri; newUri: vscode.Uri }[]): void {
    for (const { oldUri, newUri } of files) {
      const oldFolder = vscode.workspace.getWorkspaceFolder(oldUri);
      const newFolder = vscode.workspace.getWorkspaceFolder(newUri);
      if (!oldFolder || !newFolder) {
        continue;
      }
      const oldRelative = workspaceRelativePath(oldFolder, oldUri);
      const newRelative = workspaceRelativePath(newFolder, newUri);
      if (!oldRelative || !newRelative) {
        continue;
      }

      const oldEntry = this.findLoadedEntry(oldFolder);
      const newEntry = this.findLoadedEntry(newFolder);
      if (!oldEntry || !newEntry) {
        continue;
      }

      let oldChanged = false;
      let newChanged = false;
      for (const key of Object.keys(oldEntry.data.files)) {
        let target: string | undefined;
        if (key === oldRelative) {
          target = newRelative;
        } else if (key.startsWith(`${oldRelative}/`)) {
          target = `${newRelative}/${key.slice(oldRelative.length + 1)}`;
        }
        if (target === undefined) {
          continue;
        }
        const value = oldEntry.data.files[key];
        if (!value) {
          continue;
        }
        delete oldEntry.data.files[key];
        newEntry.data.files[target] = value;
        oldChanged = true;
        newChanged = true;
      }

      if (oldChanged) {
        this.scheduleSave(oldEntry);
      }
      if (newChanged && newEntry !== oldEntry) {
        this.scheduleSave(newEntry);
      }
    }
  }

  deleteUris(uris: readonly vscode.Uri[]): void {
    for (const uri of uris) {
      const folder = vscode.workspace.getWorkspaceFolder(uri);
      if (!folder) {
        continue;
      }
      const relative = workspaceRelativePath(folder, uri);
      if (!relative) {
        continue;
      }
      const entry = this.findLoadedEntry(folder);
      if (!entry) {
        continue;
      }
      let changed = false;
      for (const key of Object.keys(entry.data.files)) {
        if (key === relative || key.startsWith(`${relative}/`)) {
          delete entry.data.files[key];
          changed = true;
        }
      }
      if (changed) {
        this.scheduleSave(entry);
      }
    }
  }

  /** Write any pending changes immediately (used during deactivation). */
  async flushAll(): Promise<void> {
    const entries = [...this.entries.values()];
    for (const entry of entries) {
      if (entry.saveTimer) {
        clearTimeout(entry.saveTimer);
        entry.saveTimer = undefined;
      }
    }
    await Promise.all(entries.map((entry) => this.flushEntry(entry)));
  }

  dispose(): void {
    for (const entry of this.entries.values()) {
      if (entry.saveTimer) {
        clearTimeout(entry.saveTimer);
        entry.saveTimer = undefined;
      }
    }
  }

  private findLoadedEntry(folder: vscode.WorkspaceFolder): FolderEntry | undefined {
    const entry = this.entries.get(folder.uri.toString());
    return entry?.loaded ? entry : undefined;
  }

  private getOrCreateEntry(folder: vscode.WorkspaceFolder): FolderEntry {
    const key = folder.uri.toString();
    const existing = this.entries.get(key);
    if (existing) {
      return existing;
    }
    const fileUri = vscode.Uri.joinPath(folder.uri, ...MARKS_FILE_RELATIVE_PATH.split('/'));
    const entry: FolderEntry = {
      folder,
      fileUri,
      data: createEmptyMarksFile(),
      loaded: false,
      loading: undefined,
      dirty: false,
      saveTimer: undefined,
      writeChain: Promise.resolve(),
      disposed: false,
    };
    this.entries.set(key, entry);
    return entry;
  }

  private async readEntry(entry: FolderEntry): Promise<void> {
    try {
      entry.data = await this.readMarksFile(entry.fileUri);
    } catch (error) {
      if (!isFileNotFound(error)) {
        this.reportReadError(entry.fileUri, MARKS_FILE_RELATIVE_PATH, error);
      }
    }
  }

  private async readMarksFile(uri: vscode.Uri): Promise<MarksFile> {
    const bytes = await vscode.workspace.fs.readFile(uri);
    return parseMarksFile(new TextDecoder('utf-8').decode(bytes));
  }

  private reportReadError(uri: vscode.Uri, relativePath: string, error: unknown): void {
    const message = error instanceof Error ? error.message : String(error);
    this.output.appendLine(`[store] Failed to read ${uri.toString()}: ${message}`);
    void vscode.window.showWarningMessage(
      `Human Review Marker: Could not read ${relativePath}. Starting with no marks. ${message}`,
    );
  }

  private scheduleSave(entry: FolderEntry): void {
    if (entry.disposed) {
      return;
    }
    entry.dirty = true;
    if (entry.saveTimer) {
      clearTimeout(entry.saveTimer);
    }
    entry.saveTimer = setTimeout(() => {
      entry.saveTimer = undefined;
      void this.flushEntry(entry);
    }, SAVE_DEBOUNCE_MS);
  }

  private flushEntry(entry: FolderEntry): Promise<void> {
    if (!entry.dirty || entry.disposed) {
      return entry.writeChain;
    }
    entry.dirty = false;
    entry.writeChain = entry.writeChain.then(async () => {
      if (entry.disposed) {
        return;
      }
      const content = serializeMarksFile(entry.data);
      try {
        const directory = vscode.Uri.joinPath(entry.folder.uri, MARKS_DIRECTORY);
        await ensureDirectory(directory);
        await vscode.workspace.fs.writeFile(entry.fileUri, new TextEncoder().encode(content));
      } catch (error) {
        const message = error instanceof Error ? error.message : String(error);
        this.output.appendLine(`[store] Failed to write ${entry.fileUri.toString()}: ${message}`);
        void vscode.window.showErrorMessage(
          `Human Review Marker: Could not save ${MARKS_FILE_RELATIVE_PATH}. ${message}`,
        );
      }
    });
    return entry.writeChain;
  }
}

async function ensureDirectory(uri: vscode.Uri): Promise<void> {
  try {
    const stat = await vscode.workspace.fs.stat(uri);
    if ((stat.type & vscode.FileType.Directory) !== 0) {
      return;
    }
  } catch (error) {
    if (!isFileNotFound(error)) {
      throw error;
    }
  }
  await vscode.workspace.fs.createDirectory(uri);
}
