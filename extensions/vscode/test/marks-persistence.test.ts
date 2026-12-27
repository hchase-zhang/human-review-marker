import { mkdir, mkdtemp, readFile, readdir, rename, rm, writeFile } from 'node:fs/promises';
import * as os from 'node:os';
import * as path from 'node:path';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import { hashMarkedLines } from '../src/core/hash';
import { MarksFilePersistence } from '../src/core/marks-persistence';
import type { MarksStorageAdapter } from '../src/core/marks-persistence';
import { createEmptyMarksFile, parseMarksFile, serializeMarksFile } from '../src/core/schema';
import type { Mark, MarksFile } from '../src/core/types';

const LINES = ['const zero = 0;', 'const one = 1;', 'const two = 2;', 'const three = 3;'];

function makeMark(id: string, startLine: number, endLine: number): Mark {
  return {
    id,
    startLine,
    endLine,
    state: 'reviewed',
    textHash: hashMarkedLines(LINES, startLine, endLine),
    markedAt: '2026-12-27T00:00:00.000Z',
  };
}

function createNodeAdapter(overrides: Partial<MarksStorageAdapter> = {}): MarksStorageAdapter {
  const base: MarksStorageAdapter = {
    async readText(filePath) {
      try {
        return await readFile(filePath, 'utf8');
      } catch (error) {
        if ((error as NodeJS.ErrnoException).code === 'ENOENT') {
          return undefined;
        }
        throw error;
      }
    },
    async ensureDirectory(directoryPath) {
      await mkdir(directoryPath, { recursive: true });
    },
    async writeText(filePath, content) {
      await writeFile(filePath, content, 'utf8');
    },
    async rename(sourcePath, targetPath) {
      await rename(sourcePath, targetPath);
    },
    async deleteFileIfExists(filePath) {
      try {
        await rm(filePath);
      } catch (error) {
        if ((error as NodeJS.ErrnoException).code !== 'ENOENT') {
          throw error;
        }
      }
    },
  };
  return { ...base, ...overrides };
}

function createDeferred(): { promise: Promise<void>; resolve: () => void } {
  let resolve!: () => void;
  const promise = new Promise<void>((resolved) => {
    resolve = resolved;
  });
  return { promise, resolve };
}

async function waitFor(predicate: () => boolean, timeoutMilliseconds = 1000): Promise<void> {
  const deadline = Date.now() + timeoutMilliseconds;
  while (Date.now() < deadline) {
    if (predicate()) {
      return;
    }
    await new Promise((resolve) => setTimeout(resolve, 10));
  }
  throw new Error('Timed out waiting for condition');
}

describe('MarksFilePersistence', () => {
  let tempDirectory: string;
  let marksDirectory: string;
  let marksPath: string;
  let logs: string[];
  const persistences: MarksFilePersistence[] = [];

  beforeEach(async () => {
    tempDirectory = await mkdtemp(path.join(os.tmpdir(), 'hrm-store-'));
    marksDirectory = path.join(tempDirectory, '.human-review-marker');
    marksPath = path.join(marksDirectory, 'marks.json');
    logs = [];
  });

  afterEach(async () => {
    for (const persistence of persistences) {
      persistence.dispose();
    }
    persistences.length = 0;
    await rm(tempDirectory, { recursive: true, force: true });
  });

  function createPersistence(options: { adapter?: MarksStorageAdapter; retryDelayMilliseconds?: number } = {}): MarksFilePersistence {
    const persistence = new MarksFilePersistence({
      filePath: marksPath,
      directoryPath: marksDirectory,
      adapter: options.adapter ?? createNodeAdapter(),
      log: (message) => logs.push(message),
      retryDelayMilliseconds: options.retryDelayMilliseconds,
    });
    persistences.push(persistence);
    return persistence;
  }

  it('loads a missing file as an empty marks file without creating it', async () => {
    const persistence = createPersistence();

    await persistence.load();

    expect(persistence.getData()).toEqual(createEmptyMarksFile());
    expect(persistence.getMarksForFile('src/a.ts')).toEqual([]);
    await expect(readFile(marksPath, 'utf8')).rejects.toMatchObject({ code: 'ENOENT' });
  });

  it('serializes concurrent transactions so neither write overwrites the other', async () => {
    const persistence = createPersistence();
    await persistence.load();
    const markA = makeMark('a1', 0, 0);
    const markB = makeMark('b1', 1, 1);

    const [firstStatus, secondStatus] = await Promise.all([
      persistence.runTransaction((current) => {
        current.files['a.ts'] = { marks: [markA] };
        return current;
      }),
      persistence.runTransaction((current) => {
        current.files['b.ts'] = { marks: [markB] };
        return current;
      }),
    ]);

    expect(firstStatus).toBe('written');
    expect(secondStatus).toBe('written');
    const saved = parseMarksFile(await readFile(marksPath, 'utf8'));
    expect(saved.files['a.ts']?.marks).toEqual([markA]);
    expect(saved.files['b.ts']?.marks).toEqual([markB]);
  });

  it('applies a transaction on top of marks written to disk after the last load', async () => {
    const persistence = createPersistence();
    await persistence.load();
    const externalMark = makeMark('external', 0, 0);
    const localMark = makeMark('local', 1, 1);
    await mkdir(marksDirectory, { recursive: true });
    await writeFile(
      marksPath,
      serializeMarksFile({ version: 1, files: { 'external.ts': { marks: [externalMark] } } }),
      'utf8',
    );

    const status = await persistence.runTransaction((current) => {
      expect(current.files['external.ts']?.marks).toEqual([externalMark]);
      current.files['local.ts'] = { marks: [localMark] };
      return current;
    });

    expect(status).toBe('written');
    const saved = parseMarksFile(await readFile(marksPath, 'utf8'));
    expect(saved.files['external.ts']?.marks).toEqual([externalMark]);
    expect(saved.files['local.ts']?.marks).toEqual([localMark]);
  });

  it('skips writing when the serialized result already matches the file', async () => {
    let writeCount = 0;
    const nodeAdapter = createNodeAdapter();
    const adapter = createNodeAdapter({
      async writeText(filePath, content) {
        writeCount += 1;
        await nodeAdapter.writeText(filePath, content);
      },
    });
    const persistence = createPersistence({ adapter });
    await persistence.load();
    await persistence.runTransaction((current) => {
      current.files['a.ts'] = { marks: [makeMark('a1', 0, 0)] };
      return current;
    });
    const writesAfterCreate = writeCount;

    const status = await persistence.runTransaction((current) => current);

    expect(status).toBe('unchanged');
    expect(writeCount).toBe(writesAfterCreate);
    expect(await readdir(marksDirectory)).toEqual(['marks.json']);
  });

  it('keeps the previous complete file visible while the new content is being written', async () => {
    const baseAdapter = createNodeAdapter();
    const writeStarted = createDeferred();
    const releaseWrite = createDeferred();
    let blockTempWrite = false;
    const adapter = createNodeAdapter({
      async writeText(filePath, content) {
        if (blockTempWrite && filePath.endsWith('.tmp')) {
          blockTempWrite = false;
          await baseAdapter.writeText(filePath, content.slice(0, 8));
          writeStarted.resolve();
          await releaseWrite.promise;
          await baseAdapter.writeText(filePath, content);
          return;
        }
        await baseAdapter.writeText(filePath, content);
      },
    });
    const persistence = createPersistence({ adapter });
    await persistence.load();
    const oldMark = makeMark('old', 0, 0);
    const newMark = makeMark('new', 1, 1);
    await persistence.runTransaction((current) => {
      current.files['a.ts'] = { marks: [oldMark] };
      return current;
    });

    blockTempWrite = true;
    const pending = persistence.runTransaction((current) => {
      current.files['a.ts'] = { marks: [newMark] };
      return current;
    });
    await writeStarted.promise;

    const contentDuringWrite = await readFile(marksPath, 'utf8');
    expect(parseMarksFile(contentDuringWrite).files['a.ts']?.marks).toEqual([oldMark]);

    releaseWrite.resolve();
    expect(await pending).toBe('written');
    const contentAfterWrite = await readFile(marksPath, 'utf8');
    expect(parseMarksFile(contentAfterWrite).files['a.ts']?.marks).toEqual([newMark]);
    expect(await readdir(marksDirectory)).toEqual(['marks.json']);
  });

  it('deletes the temporary file and keeps disk content when the atomic rename fails', async () => {
    let renameShouldFail = false;
    const baseAdapter = createNodeAdapter();
    const adapter = createNodeAdapter({
      async rename(sourcePath, targetPath) {
        if (renameShouldFail) {
          throw new Error('rename failed');
        }
        await baseAdapter.rename(sourcePath, targetPath);
      },
    });
    const persistence = createPersistence({ adapter });
    await persistence.load();
    const oldMark = makeMark('old', 0, 0);
    await persistence.runTransaction((current) => {
      current.files['a.ts'] = { marks: [oldMark] };
      return current;
    });

    renameShouldFail = true;
    const status = await persistence.runTransaction((current) => {
      current.files['a.ts'] = { marks: [makeMark('new', 1, 1)] };
      return current;
    });

    expect(status).toBe('failed');
    expect(logs.some((line) => line.includes('Failed to write'))).toBe(true);
    expect(persistence.getMarksForFile('a.ts')).toEqual([oldMark]);
    const saved = parseMarksFile(await readFile(marksPath, 'utf8'));
    expect(saved.files['a.ts']?.marks).toEqual([oldMark]);
    expect(await readdir(marksDirectory)).toEqual(['marks.json']);
  });

  it('logs a corrupt file without rewriting or clearing it and aborts transactions', async () => {
    const corruptContent = '{"version":1,"files":';
    await mkdir(marksDirectory, { recursive: true });
    await writeFile(marksPath, corruptContent, 'utf8');
    let writeCount = 0;
    const nodeAdapter = createNodeAdapter();
    const adapter = createNodeAdapter({
      async writeText(filePath, content) {
        writeCount += 1;
        await nodeAdapter.writeText(filePath, content);
      },
    });
    const persistence = createPersistence({ adapter });

    await persistence.load();

    expect(logs.some((line) => line.includes('Failed to read'))).toBe(true);
    expect(await readFile(marksPath, 'utf8')).toBe(corruptContent);
    expect(writeCount).toBe(0);

    const status = await persistence.runTransaction((current) => {
      current.files['a.ts'] = { marks: [makeMark('a1', 0, 0)] };
      return current;
    });

    expect(status).toBe('failed');
    expect(writeCount).toBe(0);
    expect(await readFile(marksPath, 'utf8')).toBe(corruptContent);
  });

  it('keeps cached marks while the file is corrupt and refreshes after a delayed retry', async () => {
    const persistence = createPersistence({ retryDelayMilliseconds: 20 });
    const oldMark = makeMark('old', 0, 0);
    await mkdir(marksDirectory, { recursive: true });
    await writeFile(
      marksPath,
      serializeMarksFile({ version: 1, files: { 'a.ts': { marks: [oldMark] } } }),
      'utf8',
    );
    await persistence.load();
    expect(persistence.getMarksForFile('a.ts')).toEqual([oldMark]);

    await writeFile(marksPath, '{broken', 'utf8');
    expect(await persistence.refreshFromDisk()).toBe(false);
    expect(persistence.getMarksForFile('a.ts')).toEqual([oldMark]);
    expect(await readFile(marksPath, 'utf8')).toBe('{broken');

    const status = await persistence.runTransaction((current) => {
      current.files['b.ts'] = { marks: [makeMark('b1', 1, 1)] };
      return current;
    });
    expect(status).toBe('failed');
    expect(persistence.getMarksForFile('a.ts')).toEqual([oldMark]);

    const newMark = makeMark('new', 1, 1);
    await writeFile(
      marksPath,
      serializeMarksFile({ version: 1, files: { 'a.ts': { marks: [newMark] } } }),
      'utf8',
    );
    await waitFor(() => persistence.getMarksForFile('a.ts')[0]?.id === 'new');
    expect(persistence.getMarksForFile('a.ts')).toEqual([newMark]);
  });

  it('queues a disk refresh behind an in-flight transaction', async () => {
    const baseAdapter = createNodeAdapter();
    const writeStarted = createDeferred();
    const releaseWrite = createDeferred();
    const refreshReadStarted = createDeferred();
    const releaseRefreshRead = createDeferred();
    let blockTempWrite = false;
    let delayNextRead = false;
    let refreshReadCalled = false;
    const adapter = createNodeAdapter({
      async readText(filePath) {
        const content = await baseAdapter.readText(filePath);
        if (delayNextRead) {
          delayNextRead = false;
          refreshReadCalled = true;
          refreshReadStarted.resolve();
          await releaseRefreshRead.promise;
        }
        return content;
      },
      async writeText(filePath, content) {
        if (blockTempWrite && filePath.endsWith('.tmp')) {
          blockTempWrite = false;
          writeStarted.resolve();
          await releaseWrite.promise;
        }
        await baseAdapter.writeText(filePath, content);
      },
    });
    const persistence = createPersistence({ adapter });
    const oldMark = makeMark('old', 0, 0);
    const newMark = makeMark('new', 1, 1);
    await mkdir(marksDirectory, { recursive: true });
    await writeFile(
      marksPath,
      serializeMarksFile({ version: 1, files: { 'a.ts': { marks: [oldMark] } } }),
      'utf8',
    );
    await persistence.load();

    blockTempWrite = true;
    const pending = persistence.runTransaction((current) => {
      current.files['a.ts'] = { marks: [newMark] };
      return current;
    });
    await writeStarted.promise;
    delayNextRead = true;
    const refresh = persistence.refreshFromDisk();
    await new Promise((resolve) => setTimeout(resolve, 20));

    expect(refreshReadCalled).toBe(false);
    releaseWrite.resolve();
    expect(await pending).toBe('written');
    await refreshReadStarted.promise;
    releaseRefreshRead.resolve();
    expect(await refresh).toBe(true);
    expect(persistence.getMarksForFile('a.ts')).toEqual([newMark]);
  });

  it('reloads external marks file changes and ignores content matching the cache', async () => {
    const persistence = createPersistence();
    await persistence.load();
    const markA = makeMark('a1', 0, 0);
    await persistence.runTransaction((current) => {
      current.files['a.ts'] = { marks: [markA] };
      return current;
    });

    expect(await persistence.reloadIfExternallyChanged()).toBe(false);

    const markB = makeMark('b1', 1, 1);
    await writeFile(
      marksPath,
      serializeMarksFile({
        version: 1,
        files: { 'a.ts': { marks: [markA] }, 'b.ts': { marks: [markB] } },
      }),
      'utf8',
    );
    expect(await persistence.reloadIfExternallyChanged()).toBe(true);
    expect(persistence.getMarksForFile('b.ts')).toEqual([markB]);

    const reformatted = JSON.stringify(
      { version: 1, files: { 'b.ts': { marks: [markB] }, 'a.ts': { marks: [markA] } } },
      null,
      2,
    );
    await writeFile(marksPath, reformatted, 'utf8');
    expect(await persistence.reloadIfExternallyChanged()).toBe(false);

    await rm(marksPath);
    expect(await persistence.reloadIfExternallyChanged()).toBe(true);
    expect(persistence.getData()).toEqual(createEmptyMarksFile());
    expect(await persistence.reloadIfExternallyChanged()).toBe(false);
  });

  it('keeps cached marks when an external reload reads a corrupt file', async () => {
    const persistence = createPersistence();
    const savedMark = makeMark('saved', 0, 0);
    await mkdir(marksDirectory, { recursive: true });
    await writeFile(
      marksPath,
      serializeMarksFile({ version: 1, files: { 'a.ts': { marks: [savedMark] } } }),
      'utf8',
    );
    await persistence.load();

    await writeFile(marksPath, '{corrupt', 'utf8');
    expect(await persistence.reloadIfExternallyChanged()).toBe(false);

    expect(persistence.getMarksForFile('a.ts')).toEqual([savedMark]);
    expect(await readFile(marksPath, 'utf8')).toBe('{corrupt');
    expect(logs.some((line) => line.includes('Failed to read'))).toBe(true);
  });

  it('logs a throwing mutator and keeps the latest on-disk marks in the cache', async () => {
    const persistence = createPersistence();
    const savedMark = makeMark('saved', 0, 0);
    await mkdir(marksDirectory, { recursive: true });
    await writeFile(
      marksPath,
      serializeMarksFile({ version: 1, files: { 'a.ts': { marks: [savedMark] } } }),
      'utf8',
    );
    await persistence.load();

    const status = await persistence.runTransaction(() => {
      throw new Error('mutation failed');
    });

    expect(status).toBe('failed');
    expect(logs.some((line) => line.includes('Failed to apply marks transaction'))).toBe(true);
    expect(persistence.getMarksForFile('a.ts')).toEqual([savedMark]);
  });

  it('writes an empty files object when the last mark entry is removed', async () => {
    const persistence = createPersistence();
    await persistence.load();
    await persistence.runTransaction((current) => {
      current.files['a.ts'] = { marks: [makeMark('a1', 0, 0)] };
      return current;
    });

    const status = await persistence.runTransaction((current: MarksFile) => {
      delete current.files['a.ts'];
      return current;
    });

    expect(status).toBe('written');
    const saved = parseMarksFile(await readFile(marksPath, 'utf8'));
    expect(saved.files).toEqual({});
  });
});
