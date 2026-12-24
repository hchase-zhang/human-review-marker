import { describe, expect, it } from 'vitest';
import { hashMarkedLines } from '../src/core/hash';
import { applyMarkState } from '../src/core/marks';
import {
  createEmptyMarksFile,
  parseMarksFile,
  serializeMarksFile,
} from '../src/core/schema';
import { MARKS_FILE_VERSION } from '../src/core/types';
import type { MarksFile } from '../src/core/types';

const LINES = ['a', 'b', 'c', 'd', 'e'];
const VALID_HASH = `sha256:${'a'.repeat(64)}`;

function validHash(char: string): string {
  return `sha256:${char.repeat(64)}`;
}

function markFile(): MarksFile {
  const reviewed = applyMarkState([], LINES, 1, 2, 'reviewed', {
    now: '2026-12-24T10:00:00.000Z',
    newId: () => 'id-reviewed',
  });
  return {
    version: MARKS_FILE_VERSION,
    files: {
      'src/b.ts': { marks: reviewed },
      'src/a.ts': {
        marks: [
          {
            id: 'id-question',
            startLine: 4,
            endLine: 4,
            state: 'question',
            textHash: hashMarkedLines(LINES, 4, 4),
            markedAt: '2026-12-24T10:01:00.000Z',
          },
        ],
      },
    },
  };
}

describe('schema', () => {
  it('creates an empty version 1 marks file', () => {
    expect(createEmptyMarksFile()).toEqual({ version: 1, files: {} });
  });

  it('round-trips a marks file', () => {
    const original = markFile();
    const parsed = parseMarksFile(serializeMarksFile(original));
    expect(parsed).toEqual(original);
  });

  it('serializes keys and marks in stable sorted order', () => {
    const parsed = parseMarksFile(serializeMarksFile(markFile()));
    expect(Object.keys(parsed.files)).toEqual(['src/a.ts', 'src/b.ts']);
    const serialized = serializeMarksFile(markFile());
    expect(serialized.endsWith('\n')).toBe(true);
    expect(serialized.indexOf('src/a.ts')).toBeLessThan(serialized.indexOf('src/b.ts'));
  });

  it('drops empty file entries when serializing', () => {
    const file: MarksFile = {
      version: 1,
      files: { 'empty.ts': { marks: [] } },
    };
    expect(parseMarksFile(serializeMarksFile(file)).files).toEqual({});
  });

  it('rejects invalid JSON', () => {
    expect(() => parseMarksFile('{ not json')).toThrow(/not valid JSON/i);
  });

  it('rejects unsupported versions', () => {
    expect(() => parseMarksFile(JSON.stringify({ version: 2, files: {} }))).toThrow(/version/i);
    expect(() => parseMarksFile(JSON.stringify({ files: {} }))).toThrow(/version/i);
  });

  it('rejects non-object roots and invalid files objects', () => {
    expect(() => parseMarksFile('[]')).toThrow(/root/i);
    expect(() => parseMarksFile(JSON.stringify({ version: 1, files: [] }))).toThrow(/files/i);
  });

  it('rejects unsupported root properties', () => {
    expect(() =>
      parseMarksFile(JSON.stringify({ version: 1, files: {}, extra: true })),
    ).toThrow(/unsupported properties/i);
  });

  it('silently drops malformed marks and file entries', () => {
    const raw = JSON.stringify({
      version: 1,
      files: {
        'good.ts': {
          marks: [
            { id: 'ok', startLine: 2, endLine: 3, state: 'reviewed', textHash: VALID_HASH, markedAt: '2026-12-24T00:00:00.000Z' },
            { id: 'bad-state', startLine: 4, endLine: 4, state: 'stale', textHash: VALID_HASH, markedAt: '2026-12-24T00:00:00.000Z' },
            { id: 'bad-range', startLine: 5, endLine: 2, state: 'reviewed', textHash: VALID_HASH, markedAt: '2026-12-24T00:00:00.000Z' },
            { id: 'negative', startLine: -1, endLine: 2, state: 'reviewed', textHash: VALID_HASH, markedAt: '2026-12-24T00:00:00.000Z' },
            { id: '', startLine: 0, endLine: 0, state: 'reviewed', textHash: VALID_HASH, markedAt: '2026-12-24T00:00:00.000Z' },
            { id: 'missing-hash', startLine: 0, endLine: 0, state: 'reviewed', markedAt: '2026-12-24T00:00:00.000Z' },
            { id: 'bad-hash', startLine: 0, endLine: 0, state: 'reviewed', textHash: 'sha256:abc', markedAt: '2026-12-24T00:00:00.000Z' },
            { id: 'bad-date', startLine: 0, endLine: 0, state: 'reviewed', textHash: VALID_HASH, markedAt: '2026-12-24T00:00:00' },
            {
              id: 'extra-field',
              startLine: 0,
              endLine: 0,
              state: 'reviewed',
              textHash: VALID_HASH,
              markedAt: '2026-12-24T00:00:00.000Z',
              extra: true,
            },
            'not an object',
          ],
        },
        'bad-entry.ts': { marks: 'nope' },
        'extra-entry.ts': { marks: [], extra: true },
        'empty.ts': { marks: [] },
      },
    });

    const parsed = parseMarksFile(raw);
    expect(Object.keys(parsed.files)).toEqual(['good.ts']);
    expect(parsed.files['good.ts']?.marks).toEqual([
      { id: 'ok', startLine: 2, endLine: 3, state: 'reviewed', textHash: VALID_HASH, markedAt: '2026-12-24T00:00:00.000Z' },
    ]);
  });

  it('validates textHash and markedAt formats against the schema', () => {
    const marks = [
      ['valid', VALID_HASH, '2026-12-24T10:00:00.000Z'],
      ['offset', validHash('b'), '2026-12-24T10:00:00+08:00'],
      ['short-hash', 'sha256:abc', '2026-12-24T10:00:00.000Z'],
      ['uppercase-hash', `sha256:${'A'.repeat(64)}`, '2026-12-24T10:00:00.000Z'],
      ['no-timezone', validHash('c'), '2026-12-24T10:00:00'],
      ['bad-date', validHash('d'), '2026-02-30T10:00:00Z'],
      ['bad-offset', validHash('e'), '2026-12-24T10:00:00+24:00'],
    ].map(([id, textHash, markedAt], index) => ({
      id,
      startLine: index,
      endLine: index,
      state: 'reviewed',
      textHash,
      markedAt,
    }));

    const parsed = parseMarksFile(JSON.stringify({ version: 1, files: { 'a.ts': { marks } } }));
    expect(parsed.files['a.ts']?.marks.map((mark) => mark.id)).toEqual(['valid', 'offset']);
  });

  it('sorts marks and drops overlapping ones defensively', () => {
    const raw = JSON.stringify({
      version: 1,
      files: {
        'a.ts': {
          marks: [
            { id: 'later', startLine: 5, endLine: 6, state: 'reviewed', textHash: validHash('b'), markedAt: '2026-12-24T00:00:00.000Z' },
            { id: 'overlap', startLine: 6, endLine: 8, state: 'question', textHash: validHash('c'), markedAt: '2026-12-24T00:00:00.000Z' },
            { id: 'earlier', startLine: 1, endLine: 2, state: 'reviewed', textHash: validHash('a'), markedAt: '2026-12-24T00:00:00.000Z' },
          ],
        },
      },
    });

    const parsed = parseMarksFile(raw);
    expect(parsed.files['a.ts']?.marks.map((mark) => mark.id)).toEqual(['earlier', 'later']);
  });
});
