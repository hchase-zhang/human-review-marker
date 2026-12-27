import { createEmptyMarksFile, parseMarksFile, serializeMarksFile } from './schema';
import type { Mark, MarksFile } from './types';

/** File system operations required to persist a marks file atomically. */
export interface MarksStorageAdapter {
  /** Reads UTF-8 text, or returns undefined when the file does not exist. */
  readText(filePath: string): Promise<string | undefined>;
  ensureDirectory(directoryPath: string): Promise<void>;
  writeText(filePath: string, content: string): Promise<void>;
  /** Renames `sourcePath` over `targetPath`, replacing an existing target. */
  rename(sourcePath: string, targetPath: string): Promise<void>;
  deleteFileIfExists(filePath: string): Promise<void>;
}

export type MarksTransactionStatus = 'written' | 'unchanged' | 'failed';

export interface MarksFilePersistenceOptions {
  filePath: string;
  directoryPath: string;
  adapter: MarksStorageAdapter;
  log: (message: string) => void;
  retryDelayMilliseconds?: number;
}

type DiskReadResult = { kind: 'ok'; data: MarksFile } | { kind: 'failed' };

const DEFAULT_RETRY_DELAY_MILLISECONDS = 2000;

/**
 * Persists a single marks.json through serialized read-modify-write
 * transactions. Every transaction re-reads the latest file from disk, applies
 * the change to that data, and replaces the file atomically via a temporary
 * file in the same directory. Corrupt or unreadable files are logged and
 * retried later without dropping the cached marks or overwriting the file.
 */
export class MarksFilePersistence {
  private readonly filePath: string;
  private readonly directoryPath: string;
  private readonly adapter: MarksStorageAdapter;
  private readonly log: (message: string) => void;
  private readonly retryDelayMilliseconds: number;
  private data: MarksFile = createEmptyMarksFile();
  private lastWrittenContent: string | undefined;
  private transactionQueue: Promise<void> = Promise.resolve();
  private retryTimer: ReturnType<typeof setTimeout> | undefined;
  private tempFileCounter = 0;
  private disposed = false;

  constructor(options: MarksFilePersistenceOptions) {
    this.filePath = options.filePath;
    this.directoryPath = options.directoryPath;
    this.adapter = options.adapter;
    this.log = options.log;
    this.retryDelayMilliseconds = options.retryDelayMilliseconds ?? DEFAULT_RETRY_DELAY_MILLISECONDS;
  }

  /** Reads the latest file into the cache; missing files load as empty. */
  async load(): Promise<void> {
    await this.refreshFromDisk();
  }

  /**
   * Re-reads the file into the cache through the same serialized queue as
   * transactions. Returns false when the file is unreadable or corrupt, in
   * which case the previous cache is preserved and a retry is scheduled.
   */
  refreshFromDisk(): Promise<boolean> {
    return this.enqueueOperation(() => this.refreshFromDiskNow());
  }

  /**
   * Re-reads the file after an external change notification. Leaves the cache
   * untouched when the serialized content already matches it, including
   * events triggered by this process's own writes. Returns true only when the
   * cached marks changed.
   */
  reloadIfExternallyChanged(): Promise<boolean> {
    return this.enqueueOperation(() => this.reloadIfExternallyChangedNow());
  }

  getMarksForFile(relativePath: string): readonly Mark[] {
    return this.data.files[relativePath]?.marks ?? [];
  }

  getData(): MarksFile {
    return this.data;
  }

  listFilePaths(): string[] {
    return Object.keys(this.data.files);
  }

  /** Serialized content of the most recent successful write, for watcher dedup. */
  getLastWrittenContent(): string | undefined {
    return this.lastWrittenContent;
  }

  /**
   * Runs `mutate` against the latest file read from disk, then writes the
   * result atomically unless its serialized form already matches the file.
   * Transactions for this marks file are executed one at a time.
   */
  runTransaction(mutate: (current: MarksFile) => MarksFile): Promise<MarksTransactionStatus> {
    return this.enqueueOperation(() => this.executeTransaction(mutate));
  }

  async waitForPendingTransactions(): Promise<void> {
    await this.transactionQueue;
  }

  dispose(): void {
    this.disposed = true;
    this.clearRetryTimer();
  }

  private enqueueOperation<T>(operation: () => Promise<T>): Promise<T> {
    const result = this.transactionQueue.then(operation);
    this.transactionQueue = result.then(
      () => undefined,
      () => undefined,
    );
    return result;
  }

  private async refreshFromDiskNow(): Promise<boolean> {
    if (this.disposed) {
      return false;
    }
    const result = await this.readDiskFile();
    if (result.kind === 'failed') {
      return false;
    }
    this.clearRetryTimer();
    this.data = result.data;
    return true;
  }

  private async reloadIfExternallyChangedNow(): Promise<boolean> {
    if (this.disposed) {
      return false;
    }
    const result = await this.readDiskFile();
    if (result.kind === 'failed') {
      return false;
    }
    this.clearRetryTimer();
    const content = serializeMarksFile(result.data);
    if (content === serializeMarksFile(this.data)) {
      return false;
    }
    this.data = result.data;
    return true;
  }

  private async executeTransaction(mutate: (current: MarksFile) => MarksFile): Promise<MarksTransactionStatus> {
    if (this.disposed) {
      return 'failed';
    }
    const result = await this.readDiskFile();
    if (result.kind === 'failed') {
      return 'failed';
    }
    this.clearRetryTimer();
    const latest = result.data;
    const latestContent = serializeMarksFile(latest);
    let next: MarksFile;
    try {
      next = mutate(cloneMarksFile(latest));
    } catch (error) {
      this.log(`[store] Failed to apply marks transaction for ${this.filePath}: ${describeError(error)}`);
      this.data = latest;
      return 'failed';
    }

    const content = serializeMarksFile(next);
    this.data = latest;
    if (content === latestContent) {
      this.data = next;
      return 'unchanged';
    }

    try {
      await this.writeAtomically(content);
    } catch (error) {
      this.log(`[store] Failed to write ${this.filePath}: ${describeError(error)}`);
      return 'failed';
    }
    this.data = next;
    this.lastWrittenContent = content;
    return 'written';
  }

  private async readDiskFile(): Promise<DiskReadResult> {
    let raw: string | undefined;
    try {
      raw = await this.adapter.readText(this.filePath);
    } catch (error) {
      this.log(`[store] Failed to read ${this.filePath}: ${describeError(error)}`);
      this.scheduleRetry();
      return { kind: 'failed' };
    }
    if (raw === undefined) {
      return { kind: 'ok', data: createEmptyMarksFile() };
    }
    try {
      return { kind: 'ok', data: parseMarksFile(raw) };
    } catch (error) {
      this.log(`[store] Failed to read ${this.filePath}: ${describeError(error)}`);
      this.scheduleRetry();
      return { kind: 'failed' };
    }
  }

  private async writeAtomically(content: string): Promise<void> {
    await this.adapter.ensureDirectory(this.directoryPath);
    const tempPath = `${this.filePath}.${process.pid}-${this.tempFileCounter}.tmp`;
    this.tempFileCounter += 1;
    try {
      await this.adapter.writeText(tempPath, content);
      await this.adapter.rename(tempPath, this.filePath);
    } catch (error) {
      try {
        await this.adapter.deleteFileIfExists(tempPath);
      } catch {
        // The original write error is more relevant than cleanup failure.
      }
      throw error;
    }
  }

  private scheduleRetry(): void {
    if (this.disposed || this.retryTimer) {
      return;
    }
    this.retryTimer = setTimeout(() => {
      this.retryTimer = undefined;
      void this.refreshFromDisk();
    }, this.retryDelayMilliseconds);
    this.retryTimer.unref?.();
  }

  private clearRetryTimer(): void {
    if (this.retryTimer) {
      clearTimeout(this.retryTimer);
      this.retryTimer = undefined;
    }
  }
}

function describeError(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}

function cloneMarksFile(file: MarksFile): MarksFile {
  const files: MarksFile['files'] = {};
  for (const [relativePath, entry] of Object.entries(file.files)) {
    files[relativePath] = { marks: entry.marks.map((mark) => ({ ...mark })) };
  }
  return { version: file.version, files };
}
