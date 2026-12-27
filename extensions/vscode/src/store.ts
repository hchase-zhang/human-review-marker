import * as path from 'node:path';
import { TextDecoder, TextEncoder } from 'node:util';
import * as vscode from 'vscode';
import { MarksFilePersistence } from './core/marks-persistence';
import type { MarksStorageAdapter, MarksTransactionStatus } from './core/marks-persistence';
import { isPathAtOrUnder } from './core/source-cleanup';
import { MARKS_DIRECTORY } from './core/types';
import type { FileMarks, Mark } from './core/types';
import { isFileNotFound, workspaceRelativePath } from './paths';

interface FolderEntry {
  folder: vscode.WorkspaceFolder;
  persistence: MarksFilePersistence;
  loaded: boolean;
  loading: Promise<void> | undefined;
  disposed: boolean;
}

export interface MarksDeletionResult {
  status: MarksTransactionStatus;
  removedMarks: number;
}

/**
 * Owns the per-workspace-folder marks files:
 *   <workspaceFolder>/.human-review-marker/marks.json
 *
 * Reads come from the per-folder cache kept in sync with the file. All writes
 * go through read-modify-write transactions in {@link MarksFilePersistence}, so
 * concurrent operations for one folder are serialized and applied to the latest
 * on-disk content. Marks are local only. No network, no git integration.
 */
export class MarkStore implements vscode.Disposable {
  private readonly entries = new Map<string, FolderEntry>();
  private readonly storageAdapter = createWorkspaceStorageAdapter();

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
      entry.loading = entry.persistence.load().finally(() => {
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
    return entry.persistence.getMarksForFile(relativePath);
  }

  getTrackedFilePaths(folder: vscode.WorkspaceFolder): readonly string[] {
    const entry = this.findLoadedEntry(folder);
    if (!entry) {
      return [];
    }
    return entry.persistence.listFilePaths();
  }

  /**
   * Re-reads the folder's marks file from disk into the cache. Returns true
   * when the cached marks changed; missing files clear the cache, while
   * corrupt files keep the previous cache and rely on delayed retries.
   */
  async reloadFolder(folder: vscode.WorkspaceFolder): Promise<boolean> {
    const entry = await this.getLoadedEntry(folder);
    if (!entry) {
      return false;
    }
    return entry.persistence.reloadIfExternallyChanged();
  }

  /**
   * Replaces the marks for one file inside a read-modify-write transaction.
   * `mutate` receives the latest marks read from disk; returning an empty array
   * removes the file entry.
   */
  async updateFileMarks(
    folder: vscode.WorkspaceFolder,
    relativePath: string,
    mutate: (currentMarks: readonly Mark[]) => readonly Mark[],
  ): Promise<MarksTransactionStatus> {
    const entry = await this.getLoadedEntry(folder);
    if (!entry) {
      return 'failed';
    }
    return entry.persistence.runTransaction((current) => {
      const currentMarks = current.files[relativePath]?.marks ?? [];
      const nextMarks = mutate(currentMarks);
      if (nextMarks.length === 0) {
        delete current.files[relativePath];
      } else {
        current.files[relativePath] = { marks: nextMarks.map((mark) => ({ ...mark })) };
      }
      return current;
    });
  }

  /** Removes the marks entry for a path and for any entries under that directory prefix. */
  async deleteFileMarks(folder: vscode.WorkspaceFolder, relativePath: string): Promise<MarksTransactionStatus> {
    const result = await this.deleteFileMarksForPaths(folder, [relativePath]);
    return result.status;
  }

  /**
   * Removes the marks entries for each path (and any entries under those
   * directory prefixes) in one transaction.
   */
  async deleteFileMarksForPaths(
    folder: vscode.WorkspaceFolder,
    relativePaths: readonly string[],
  ): Promise<MarksDeletionResult> {
    const entry = await this.getLoadedEntry(folder);
    if (!entry) {
      return { status: 'failed', removedMarks: 0 };
    }
    let removedMarks = 0;
    const status = await entry.persistence.runTransaction((current) => {
      for (const relativePath of relativePaths) {
        removedMarks += removeMarksUnderPath(current.files, relativePath);
      }
      return current;
    });
    return { status, removedMarks };
  }

  removeFolders(folders: readonly vscode.WorkspaceFolder[]): void {
    for (const folder of folders) {
      const key = folder.uri.toString();
      const entry = this.entries.get(key);
      if (!entry) {
        continue;
      }
      entry.disposed = true;
      entry.persistence.dispose();
      this.entries.delete(key);
    }
  }

  async renameFiles(files: readonly { oldUri: vscode.Uri; newUri: vscode.Uri }[]): Promise<void> {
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
      if (oldFolder.uri.toString() === newFolder.uri.toString() && oldRelative === newRelative) {
        continue;
      }

      const oldEntry = await this.getLoadedEntry(oldFolder);
      const newEntry = await this.getLoadedEntry(newFolder);
      if (!oldEntry || !newEntry) {
        continue;
      }

      if (oldEntry === newEntry) {
        await oldEntry.persistence.runTransaction((current) => {
          migrateMarksInFile(current.files, oldRelative, newRelative);
          return current;
        });
        continue;
      }

      const movedEntries: [originalKey: string, targetKey: string, entry: FileMarks][] = [];
      const removalStatus = await oldEntry.persistence.runTransaction((current) => {
        for (const key of Object.keys(current.files)) {
          const target = mapRenamedPath(key, oldRelative, newRelative);
          if (target === undefined) {
            continue;
          }
          const entry = current.files[key];
          if (!entry) {
            continue;
          }
          delete current.files[key];
          movedEntries.push([key, target, entry]);
        }
        return current;
      });
      if (removalStatus === 'failed' || movedEntries.length === 0) {
        continue;
      }
      const additionStatus = await newEntry.persistence.runTransaction((current) => {
        for (const [, target, entry] of movedEntries) {
          current.files[target] = entry;
        }
        return current;
      });
      if (additionStatus === 'failed') {
        this.output.appendLine(
          `[store] Failed to write moved marks for ${newFolder.uri.toString()}/${newRelative}; restoring ${oldRelative}.`,
        );
        const restoreStatus = await oldEntry.persistence.runTransaction((current) => {
          for (const [originalKey, , entry] of movedEntries) {
            current.files[originalKey] = entry;
          }
          return current;
        });
        if (restoreStatus === 'failed') {
          this.output.appendLine(
            `[store] Failed to restore marks for ${oldFolder.uri.toString()}/${oldRelative} after rename.`,
          );
        }
      }
    }
  }

  async deleteUris(uris: readonly vscode.Uri[]): Promise<void> {
    for (const uri of uris) {
      const folder = vscode.workspace.getWorkspaceFolder(uri);
      if (!folder) {
        continue;
      }
      const relative = workspaceRelativePath(folder, uri);
      if (!relative) {
        continue;
      }
      await this.deleteFileMarks(folder, relative);
    }
  }

  /** Wait for any queued transactions to finish (used during deactivation). */
  async flushAll(): Promise<void> {
    await Promise.all([...this.entries.values()].map((entry) => entry.persistence.waitForPendingTransactions()));
  }

  dispose(): void {
    for (const entry of this.entries.values()) {
      entry.persistence.dispose();
    }
  }

  private findLoadedEntry(folder: vscode.WorkspaceFolder): FolderEntry | undefined {
    const entry = this.entries.get(folder.uri.toString());
    return entry?.loaded ? entry : undefined;
  }

  private async getLoadedEntry(folder: vscode.WorkspaceFolder): Promise<FolderEntry | undefined> {
    await this.ensureFolderLoaded(folder);
    const entry = this.findLoadedEntry(folder);
    return entry && !entry.disposed ? entry : undefined;
  }

  private getOrCreateEntry(folder: vscode.WorkspaceFolder): FolderEntry {
    const key = folder.uri.toString();
    const existing = this.entries.get(key);
    if (existing) {
      return existing;
    }
    const filePath = path.join(folder.uri.fsPath, MARKS_DIRECTORY, 'marks.json');
    const entry: FolderEntry = {
      folder,
      persistence: new MarksFilePersistence({
        filePath,
        directoryPath: path.dirname(filePath),
        adapter: this.storageAdapter,
        log: (message) => this.output.appendLine(message),
      }),
      loaded: false,
      loading: undefined,
      disposed: false,
    };
    this.entries.set(key, entry);
    return entry;
  }
}

function removeMarksUnderPath(files: Record<string, FileMarks>, relativePath: string): number {
  let removedMarks = 0;
  for (const key of Object.keys(files)) {
    if (!isPathAtOrUnder(key, relativePath)) {
      continue;
    }
    const entry = files[key];
    if (entry) {
      removedMarks += entry.marks.length;
    }
    delete files[key];
  }
  return removedMarks;
}

function mapRenamedPath(key: string, oldRelativePath: string, newRelativePath: string): string | undefined {
  if (key === oldRelativePath) {
    return newRelativePath;
  }
  if (key.startsWith(`${oldRelativePath}/`)) {
    return `${newRelativePath}/${key.slice(oldRelativePath.length + 1)}`;
  }
  return undefined;
}

function migrateMarksInFile(
  files: Record<string, FileMarks>,
  oldRelativePath: string,
  newRelativePath: string,
): void {
  const movedEntries: [string, FileMarks][] = [];
  for (const key of Object.keys(files)) {
    const target = mapRenamedPath(key, oldRelativePath, newRelativePath);
    if (target === undefined) {
      continue;
    }
    const entry = files[key];
    if (!entry) {
      continue;
    }
    delete files[key];
    movedEntries.push([target, entry]);
  }
  for (const [target, entry] of movedEntries) {
    files[target] = entry;
  }
}

function createWorkspaceStorageAdapter(): MarksStorageAdapter {
  const decoder = new TextDecoder('utf-8');
  const encoder = new TextEncoder();
  return {
    async readText(filePath) {
      try {
        const bytes = await vscode.workspace.fs.readFile(vscode.Uri.file(filePath));
        return decoder.decode(bytes);
      } catch (error) {
        if (isFileNotFound(error)) {
          return undefined;
        }
        throw error;
      }
    },
    async ensureDirectory(directoryPath) {
      const uri = vscode.Uri.file(directoryPath);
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
    },
    async writeText(filePath, content) {
      await vscode.workspace.fs.writeFile(vscode.Uri.file(filePath), encoder.encode(content));
    },
    async rename(sourcePath, targetPath) {
      await vscode.workspace.fs.rename(vscode.Uri.file(sourcePath), vscode.Uri.file(targetPath), {
        overwrite: true,
      });
    },
    async deleteFileIfExists(filePath) {
      try {
        await vscode.workspace.fs.delete(vscode.Uri.file(filePath), { useTrash: false });
      } catch (error) {
        if (!isFileNotFound(error)) {
          throw error;
        }
      }
    },
  };
}
