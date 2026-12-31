import { describe, expect, it } from 'vitest';
import { applyTextChangesToMarks } from '../src/core/changes';
import { applyDraftChanges, createMarkDraftWithChanges } from '../src/core/draft';
import {
  computeLineChanges,
  normalizeTextForComparison,
  resolveDocumentState,
  splitSourceTextLines,
} from '../src/core/document-state';
import { hashMarkedLines } from '../src/core/hash';
import type { Mark } from '../src/core/types';

function createMark(
  id: string,
  startLine: number,
  endLine: number,
  lines: readonly string[],
): Mark {
  return {
    id,
    startLine,
    endLine,
    state: 'reviewed',
    textHash: hashMarkedLines(lines, startLine, endLine),
    markedAt: '2026-12-27T10:00:00.000Z',
  };
}

describe('resolveDocumentState', () => {
  it('is clean when the document is not dirty and both texts match', () => {
    expect(resolveDocumentState(false, 'const a = 1;\nconst b = 2;\n', 'const a = 1;\nconst b = 2;\n')).toBe(
      'clean',
    );
  });

  it('is dirty when the document has unsaved changes even if text matches', () => {
    expect(resolveDocumentState(true, 'same', 'same')).toBe('dirty');
  });

  it('is dirty when the buffer differs from the source file', () => {
    expect(resolveDocumentState(false, 'const a = 1;\n', 'const a = 2;\n')).toBe('dirty');
  });

  it('ignores a leading byte order mark on either side', () => {
    expect(resolveDocumentState(false, '\uFEFFconst a = 1;\n', 'const a = 1;\n')).toBe('clean');
    expect(resolveDocumentState(false, 'const a = 1;\n', '\uFEFFconst a = 1;\n')).toBe('clean');
  });

  it('treats CRLF and CR line endings as equivalent to LF', () => {
    expect(resolveDocumentState(false, 'a\r\nb\r\n', 'a\nb\n')).toBe('clean');
    expect(resolveDocumentState(false, 'a\rb\r', 'a\nb\n')).toBe('clean');
  });

  it('does not ignore content differences after normalization', () => {
    expect(resolveDocumentState(false, '\uFEFFa\r\nb', 'a\nb\n')).toBe('dirty');
  });
});

describe('normalizeTextForComparison', () => {
  it('strips only a leading byte order mark', () => {
    expect(normalizeTextForComparison('\uFEFFa\r\nb\rc\uFEFF')).toBe('a\nb\nc\uFEFF');
  });
});

describe('splitSourceTextLines', () => {
  it('splits normalized source text into editor-style lines', () => {
    expect(splitSourceTextLines('\uFEFFa\r\nb\rc\n')).toEqual(['a', 'b', 'c', '']);
    expect(splitSourceTextLines('single')).toEqual(['single']);
    expect(splitSourceTextLines('')).toEqual(['']);
  });
});

describe('computeLineChanges', () => {
  it('inserts a whole line at the top and shifts marks down', () => {
    const before = ['a', 'b', 'c', ''];
    const after = ['// unsaved', 'a', 'b', 'c', ''];
    const mark = createMark('m1', 2, 2, before);

    const changes = computeLineChanges(before, after);
    const shifted = applyTextChangesToMarks([mark], changes, after);

    expect(changes).toEqual([
      { startLine: 0, startCharacter: 0, endLine: 0, endCharacter: 0, text: '// unsaved\n' },
    ]);
    expect(shifted).toEqual([{ ...mark, startLine: 3, endLine: 3 }]);
  });

  it('deletes lines above a mark and shifts it up, while deleting the marked line removes it', () => {
    const before = ['zero', 'one', 'two', 'three', 'four'];
    const after = ['two', 'three', 'four'];
    const mark = createMark('m1', 3, 3, before);

    const changes = computeLineChanges(before, after);
    expect(changes).toEqual([
      { startLine: 0, startCharacter: 0, endLine: 2, endCharacter: 0, text: '' },
    ]);
    expect(applyTextChangesToMarks([mark], changes, after)).toEqual([
      { ...mark, startLine: 1, endLine: 1 },
    ]);

    const beforeDeleteMark = ['zero', 'one', 'two', 'three'];
    const afterDeleteMark = ['zero', 'one', 'three'];
    const markedLine = createMark('m2', 2, 2, beforeDeleteMark);
    const deleteMarkedLineChanges = computeLineChanges(beforeDeleteMark, afterDeleteMark);
    expect(deleteMarkedLineChanges).toEqual([
      { startLine: 2, startCharacter: 0, endLine: 3, endCharacter: 0, text: '' },
    ]);
    expect(applyTextChangesToMarks([markedLine], deleteMarkedLineChanges, afterDeleteMark)).toEqual(
      [],
    );
  });

  it('removes a mark when its line text changes without moving the line', () => {
    const before = ['a', 'b', 'c'];
    const after = ['a', 'B', 'c'];
    const mark = createMark('m1', 1, 1, before);

    const changes = computeLineChanges(before, after);
    expect(changes).toEqual([
      { startLine: 1, startCharacter: 0, endLine: 2, endCharacter: 0, text: 'B\n' },
    ]);
    expect(applyTextChangesToMarks([mark], changes, after)).toEqual([]);

    const draft = createMarkDraftWithChanges([mark], changes, after);
    expect(draft.marks).toEqual([]);
    expect([...draft.baseIds]).toEqual(['m1']);
    const undone = applyDraftChanges(draft, computeLineChanges(after, before), before);
    expect(undone.marks).toEqual([]);
  });

  it('shifts untouched marks when an unmarked line changes and lines are inserted above', () => {
    const before = ['a', 'b', 'c', 'd', 'e', 'f'];
    const after = ['// top1', '// top2', 'a', 'B', 'c', 'd', 'e', 'f'];
    const touchedMark = createMark('touched', 1, 1, before);
    const keptMark = createMark('kept', 2, 3, before);

    const changes = computeLineChanges(before, after);
    const result = applyTextChangesToMarks([touchedMark, keptMark], changes, after);

    expect(result).toEqual([{ ...keptMark, startLine: 4, endLine: 5 }]);
  });

  it('handles empty files and identical inputs without invalid coordinates', () => {
    expect(computeLineChanges(['a', 'b'], ['a', 'b'])).toEqual([]);
    expect(computeLineChanges([], [])).toEqual([]);
    expect(computeLineChanges([''], [''])).toEqual([]);
    expect(computeLineChanges([], [''])).toEqual([
      { startLine: 0, startCharacter: 0, endLine: 0, endCharacter: 0, text: '\n' },
    ]);
    expect(computeLineChanges([''], [])).toEqual([
      { startLine: 0, startCharacter: 0, endLine: 1, endCharacter: 0, text: '' },
    ]);

    const emptyLineMark = createMark('empty', 0, 0, ['']);
    const cleared = applyTextChangesToMarks(
      [emptyLineMark],
      computeLineChanges([''], ['x']),
      ['x'],
    );
    expect(cleared).toEqual([]);
    for (const change of computeLineChanges([''], ['x', 'y'])) {
      expect(Number.isFinite(change.startLine)).toBe(true);
      expect(Number.isFinite(change.endLine)).toBe(true);
      expect(Number.isFinite(change.startCharacter)).toBe(true);
      expect(Number.isFinite(change.endCharacter)).toBe(true);
    }
  });

  it('falls back to one replacement hunk for very large differing regions', () => {
    const before = Array.from({ length: 1001 }, (_, index) => `before-${index}`);
    const after = Array.from({ length: 1001 }, (_, index) => `after-${index}`);
    const mark = createMark('m1', 500, 500, before);

    const changes = computeLineChanges(before, after);

    expect(changes).toEqual([
      {
        startLine: 0,
        startCharacter: 0,
        endLine: 1001,
        endCharacter: 0,
        text: `${after.join('\n')}\n`,
      },
    ]);
    expect(applyTextChangesToMarks([mark], changes, after)).toEqual([]);
  });
});
