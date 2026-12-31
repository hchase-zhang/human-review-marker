import { describe, expect, it } from 'vitest';
import { hashMarkedLines } from '../src/core/hash';
import {
  applyMarkState,
  clearMarksInRange,
  isRangeFullyCoveredByState,
  marksEqual,
  normalizeMarks,
  validateMarksAgainstLines,
} from '../src/core/marks';
import type { MarkOperationContext } from '../src/core/marks';
import type { Mark } from '../src/core/types';

const LINES = ['zero', 'one', 'two', 'three', 'four', 'five', 'six', 'seven', 'eight', 'nine'];

function context(next = 1, now = '2026-12-24T10:00:00.000Z'): MarkOperationContext {
  let counter = next;
  return {
    now,
    newId: () => `m${counter++}`,
  };
}

function idGenerator(next = 1): () => string {
  let counter = next;
  return () => `c${counter++}`;
}

describe('applyMarkState', () => {
  it('creates a reviewed mark for the selected lines', () => {
    const marks = applyMarkState([], LINES, 2, 4, 'reviewed', context());

    expect(marks).toEqual([
      {
        id: 'm1',
        startLine: 2,
        endLine: 4,
        state: 'reviewed',
        textHash: hashMarkedLines(LINES, 2, 4),
        markedAt: '2026-12-24T10:00:00.000Z',
      },
    ]);
  });

  it('creates a question mark', () => {
    const marks = applyMarkState([], LINES, 1, 1, 'question', context());

    expect(marks).toHaveLength(1);
    expect(marks[0]).toMatchObject({ startLine: 1, endLine: 1, state: 'question' });
  });

  it('does nothing when marking the same range with the same state again', () => {
    const marked = applyMarkState([], LINES, 2, 4, 'reviewed', context());
    const updated = applyMarkState(marked, LINES, 2, 4, 'reviewed', context(10, '2026-12-24T11:00:00.000Z'));

    expect(updated).toEqual(marked);
    expect(updated[0]?.id).toBe('m1');
    expect(updated[0]?.markedAt).toBe('2026-12-24T10:00:00.000Z');
  });

  it('does nothing when marking a sub-range of an existing mark with the same state', () => {
    const marked = applyMarkState([], LINES, 2, 6, 'reviewed', context());
    const updated = applyMarkState(marked, LINES, 3, 4, 'reviewed', context(10));

    expect(updated).toEqual(marked);
  });

  it('keeps adjacent reviewed blocks separate when marking a partially covered range', () => {
    const marked = applyMarkState([], LINES, 2, 4, 'reviewed', context());
    const updated = applyMarkState(marked, LINES, 4, 6, 'reviewed', context(10, '2026-12-24T11:00:00.000Z'));

    expect(updated).toEqual([
      {
        id: 'm10',
        startLine: 2,
        endLine: 3,
        state: 'reviewed',
        textHash: hashMarkedLines(LINES, 2, 3),
        markedAt: '2026-12-24T10:00:00.000Z',
      },
      {
        id: 'm11',
        startLine: 4,
        endLine: 6,
        state: 'reviewed',
        textHash: hashMarkedLines(LINES, 4, 6),
        markedAt: '2026-12-24T11:00:00.000Z',
      },
    ]);
  });

  it('does not merge two separately created adjacent same-state blocks', () => {
    const first = applyMarkState([], LINES, 0, 1, 'reviewed', context());
    const second = applyMarkState(first, LINES, 2, 3, 'reviewed', context(10));

    expect(second).toEqual([
      expect.objectContaining({ id: 'm1', startLine: 0, endLine: 1, state: 'reviewed' }),
      expect.objectContaining({ id: 'm10', startLine: 2, endLine: 3, state: 'reviewed' }),
    ]);
  });

  it('fills a gap between two reviewed marks with one mark covering the whole range', () => {
    const first = applyMarkState([], LINES, 2, 2, 'reviewed', context());
    const second = applyMarkState(first, LINES, 4, 4, 'reviewed', context(10));
    const updated = applyMarkState(second, LINES, 2, 4, 'reviewed', context(20, '2026-12-24T12:00:00.000Z'));

    expect(updated).toEqual([
      {
        id: 'm20',
        startLine: 2,
        endLine: 4,
        state: 'reviewed',
        textHash: hashMarkedLines(LINES, 2, 4),
        markedAt: '2026-12-24T12:00:00.000Z',
      },
    ]);
  });

  it('overrides other-state marks inside the range and crops marks extending outside it', () => {
    const reviewed = applyMarkState([], LINES, 2, 4, 'reviewed', context());
    const updated = applyMarkState(reviewed, LINES, 3, 6, 'question', context(10, '2026-12-24T11:00:00.000Z'));

    expect(updated).toEqual([
      {
        id: 'm10',
        startLine: 2,
        endLine: 2,
        state: 'reviewed',
        textHash: hashMarkedLines(LINES, 2, 2),
        markedAt: '2026-12-24T10:00:00.000Z',
      },
      {
        id: 'm11',
        startLine: 3,
        endLine: 6,
        state: 'question',
        textHash: hashMarkedLines(LINES, 3, 6),
        markedAt: '2026-12-24T11:00:00.000Z',
      },
    ]);
  });

  it('converts a fully covered mark to the other state', () => {
    const reviewed = applyMarkState([], LINES, 2, 4, 'reviewed', context());
    const updated = applyMarkState(reviewed, LINES, 2, 4, 'question', context(10));

    expect(updated).toHaveLength(1);
    expect(updated[0]).toMatchObject({ startLine: 2, endLine: 4, state: 'question', id: 'm10' });
    expect(updated[0]?.textHash).toBe(hashMarkedLines(LINES, 2, 4));
  });

  it('replaces a mixture of states when marking with either state', () => {
    const first = applyMarkState([], LINES, 1, 1, 'reviewed', context());
    const second = applyMarkState(first, LINES, 2, 2, 'question', context(10));
    const third = applyMarkState(second, LINES, 3, 3, 'reviewed', context(20));
    const updated = applyMarkState(third, LINES, 1, 3, 'reviewed', context(30));

    expect(updated).toHaveLength(1);
    expect(updated[0]).toMatchObject({ startLine: 1, endLine: 3, state: 'reviewed' });
    expect(updated[0]?.textHash).toBe(hashMarkedLines(LINES, 1, 3));
  });

  it('does not remove a reviewed mark when marking question over it', () => {
    const reviewed = applyMarkState([], LINES, 2, 4, 'reviewed', context());
    const updated = applyMarkState(reviewed, LINES, 2, 4, 'question', context(10));

    expect(updated).toHaveLength(1);
    expect(updated[0]?.state).toBe('question');
  });

  it('overwrites a smaller mark when marking a larger range', () => {
    const marked = applyMarkState([], LINES, 3, 3, 'reviewed', context());
    const updated = applyMarkState(marked, LINES, 2, 4, 'question', context(10));

    expect(updated).toEqual([
      expect.objectContaining({ startLine: 2, endLine: 4, state: 'question', id: 'm10' }),
    ]);
  });

  it('clamps out-of-bounds ranges to the document', () => {
    const marks = applyMarkState([], LINES, -3, 99, 'reviewed', context());

    expect(marks).toHaveLength(1);
    expect(marks[0]).toMatchObject({ startLine: 0, endLine: LINES.length - 1 });
  });

  it('returns no marks for an empty document', () => {
    expect(applyMarkState([], [], 0, 0, 'reviewed', context())).toEqual([]);
  });
});

describe('clearMarksInRange', () => {
  it('removes a mark when clearing its exact range', () => {
    const marked = applyMarkState([], LINES, 2, 4, 'reviewed', context());
    expect(clearMarksInRange(marked, LINES, 2, 4, idGenerator())).toEqual([]);
  });

  it('splits a mark when clearing a range in the middle', () => {
    const marked = applyMarkState([], LINES, 2, 6, 'reviewed', context());
    const updated = clearMarksInRange(marked, LINES, 4, 5, idGenerator(10));

    expect(updated).toEqual([
      {
        id: 'c10',
        startLine: 2,
        endLine: 3,
        state: 'reviewed',
        textHash: hashMarkedLines(LINES, 2, 3),
        markedAt: '2026-12-24T10:00:00.000Z',
      },
      {
        id: 'c11',
        startLine: 6,
        endLine: 6,
        state: 'reviewed',
        textHash: hashMarkedLines(LINES, 6, 6),
        markedAt: '2026-12-24T10:00:00.000Z',
      },
    ]);
  });

  it('crops the start of a mark', () => {
    const marked = applyMarkState([], LINES, 2, 6, 'reviewed', context());
    const updated = clearMarksInRange(marked, LINES, 2, 3, idGenerator());

    expect(updated).toEqual([
      {
        id: 'c1',
        startLine: 4,
        endLine: 6,
        state: 'reviewed',
        textHash: hashMarkedLines(LINES, 4, 6),
        markedAt: '2026-12-24T10:00:00.000Z',
      },
    ]);
  });

  it('crops the end of a mark', () => {
    const marked = applyMarkState([], LINES, 2, 6, 'reviewed', context());
    const updated = clearMarksInRange(marked, LINES, 5, 6, idGenerator());

    expect(updated).toEqual([
      {
        id: 'c1',
        startLine: 2,
        endLine: 4,
        state: 'reviewed',
        textHash: hashMarkedLines(LINES, 2, 4),
        markedAt: '2026-12-24T10:00:00.000Z',
      },
    ]);
  });

  it('splits a question mark when clearing a range in the middle', () => {
    const marked = applyMarkState([], LINES, 2, 4, 'question', context());
    const updated = clearMarksInRange(marked, LINES, 3, 3, idGenerator(10));

    expect(updated).toEqual([
      expect.objectContaining({ id: 'c10', startLine: 2, endLine: 2, state: 'question' }),
      expect.objectContaining({ id: 'c11', startLine: 4, endLine: 4, state: 'question' }),
    ]);
  });

  it('clears marks of any state across the selection', () => {
    const first = applyMarkState([], LINES, 1, 1, 'reviewed', context());
    const second = applyMarkState(first, LINES, 2, 2, 'question', context(10));
    const third = applyMarkState(second, LINES, 3, 3, 'reviewed', context(20));
    const updated = clearMarksInRange(third, LINES, 0, LINES.length - 1, idGenerator(30));

    expect(updated).toEqual([]);
  });

  it('clears only the intersecting part of several marks and keeps the rest', () => {
    const first = applyMarkState([], LINES, 2, 4, 'reviewed', context());
    const second = applyMarkState(first, LINES, 6, 8, 'question', context(10));
    const updated = clearMarksInRange(second, LINES, 3, 6, idGenerator(20));

    expect(updated).toEqual([
      {
        id: 'c20',
        startLine: 2,
        endLine: 2,
        state: 'reviewed',
        textHash: hashMarkedLines(LINES, 2, 2),
        markedAt: '2026-12-24T10:00:00.000Z',
      },
      {
        id: 'c21',
        startLine: 7,
        endLine: 8,
        state: 'question',
        textHash: hashMarkedLines(LINES, 7, 8),
        markedAt: '2026-12-24T10:00:00.000Z',
      },
    ]);
  });

  it('keeps marks completely outside the cleared range', () => {
    const marked = applyMarkState([], LINES, 1, 2, 'reviewed', context());
    const updated = clearMarksInRange(marked, LINES, 5, 7, idGenerator());

    expect(updated).toEqual(marked);
  });

  it('is a no-op when no mark intersects the cleared range', () => {
    const marked = applyMarkState([], LINES, 2, 4, 'reviewed', context());
    const updated = clearMarksInRange(marked, LINES, 7, 8, idGenerator());

    expect(updated).toEqual(marked);
    expect(updated[0]?.id).toBe('m1');
  });

  it('clamps out-of-bounds ranges to the document', () => {
    const marked = applyMarkState([], LINES, 2, 4, 'reviewed', context());
    expect(clearMarksInRange(marked, LINES, -5, 99, idGenerator())).toEqual([]);
  });

  it('returns no marks for an empty document', () => {
    expect(clearMarksInRange([], [], 0, 0, idGenerator())).toEqual([]);
  });
});

describe('isRangeFullyCoveredByState', () => {
  const marks = applyMarkState([], LINES, 2, 4, 'reviewed', context());

  it('is true only when every line is covered by the requested state', () => {
    expect(isRangeFullyCoveredByState(marks, 2, 4, 'reviewed')).toBe(true);
    expect(isRangeFullyCoveredByState(marks, 3, 3, 'reviewed')).toBe(true);
    expect(isRangeFullyCoveredByState(marks, 1, 4, 'reviewed')).toBe(false);
    expect(isRangeFullyCoveredByState(marks, 2, 4, 'question')).toBe(false);
    expect(isRangeFullyCoveredByState([], 0, 0, 'reviewed')).toBe(false);
  });
});

describe('validateMarksAgainstLines', () => {
  it('keeps marks whose text still matches', () => {
    const marks = applyMarkState([], LINES, 2, 4, 'reviewed', context());
    expect(validateMarksAgainstLines(marks, LINES)).toEqual(marks);
  });

  it('drops a mark when any marked line changed', () => {
    const marks = applyMarkState([], LINES, 2, 4, 'reviewed', context());
    const changed = [...LINES];
    changed[3] = 'modified';
    expect(validateMarksAgainstLines(marks, changed)).toEqual([]);
  });

  it('drops a mark when its recorded lines are out of bounds', () => {
    const marks = applyMarkState([], LINES, 8, 9, 'reviewed', context());
    expect(validateMarksAgainstLines(marks, LINES.slice(0, 8))).toEqual([]);
  });

  it('drops a mark when lines were inserted above it while it was not tracked', () => {
    const marks = applyMarkState([], LINES, 2, 4, 'reviewed', context());
    const shifted = ['inserted', ...LINES];
    // Same recorded line numbers now point at different content.
    expect(validateMarksAgainstLines(marks, shifted)).toEqual([]);
  });

  it('keeps marks when only unmarked lines outside the range changed', () => {
    const marks = applyMarkState([], LINES, 2, 4, 'reviewed', context());
    const changed = [...LINES];
    changed[0] = 'top changed';
    changed[9] = 'bottom changed';
    expect(validateMarksAgainstLines(marks, changed)).toEqual(marks);
  });

  it('keeps only the marks that match the buffer lines when other marks are stale', () => {
    const reviewed = applyMarkState([], LINES, 1, 2, 'reviewed', context());
    const question = applyMarkState(reviewed, LINES, 5, 6, 'question', context(10));
    const changed = [...LINES];
    changed[6] = 'modified';

    expect(validateMarksAgainstLines(question, changed)).toEqual([reviewed[0]]);
  });
});

describe('marksEqual', () => {
  it('compares mark fields', () => {
    const marks: Mark[] = applyMarkState([], LINES, 2, 4, 'reviewed', context());
    const copy = marks.map((mark) => ({ ...mark }));
    expect(marksEqual(marks, copy)).toBe(true);
    copy[0]!.endLine = 5;
    expect(marksEqual(marks, copy)).toBe(false);
    expect(marksEqual(marks, [])).toBe(false);
  });
});

describe('stale mark handling', () => {
  const before = ['a', 'b', 'c', 'd'];
  const after = ['A', 'b', 'c', 'd'];

  it('applyMarkState drops a stale mark instead of refreshing its hash when marking another range', () => {
    const stale = applyMarkState([], before, 0, 1, 'reviewed', context());
    const updated = applyMarkState(stale, after, 3, 3, 'reviewed', context(10, '2026-12-24T11:00:00.000Z'));

    expect(updated).toEqual([
      {
        id: 'm10',
        startLine: 3,
        endLine: 3,
        state: 'reviewed',
        textHash: hashMarkedLines(after, 3, 3),
        markedAt: '2026-12-24T11:00:00.000Z',
      },
    ]);
    expect(updated.some((mark) => mark.textHash === hashMarkedLines(after, 0, 1))).toBe(false);
  });

  it('applyMarkState replaces a stale mark when its range is marked again', () => {
    const stale = applyMarkState([], before, 0, 1, 'reviewed', context());
    const updated = applyMarkState(stale, after, 0, 1, 'reviewed', context(10, '2026-12-24T11:00:00.000Z'));

    expect(updated).toEqual([
      {
        id: 'm10',
        startLine: 0,
        endLine: 1,
        state: 'reviewed',
        textHash: hashMarkedLines(after, 0, 1),
        markedAt: '2026-12-24T11:00:00.000Z',
      },
    ]);
  });

  it('clearMarksInRange drops a stale mark instead of refreshing its hash when clearing another range', () => {
    const stale = applyMarkState([], before, 0, 1, 'reviewed', context());
    const withOther = applyMarkState(stale, before, 3, 3, 'reviewed', context(10));
    const updated = clearMarksInRange(withOther, after, 3, 3, idGenerator(20));

    expect(updated).toEqual([]);
  });

  it('normalizeMarks preserves the hash of an unchanged mark', () => {
    const marked = applyMarkState([], before, 0, 1, 'reviewed', context());
    const normalized = normalizeMarks(marked, after);

    expect(normalized).toEqual(marked);
  });

  it('normalizeMarks keeps adjacent same-state marks separate with their original hashes', () => {
    const first = applyMarkState([], LINES, 1, 1, 'reviewed', context());
    const second = applyMarkState([], LINES, 2, 3, 'reviewed', context(10));
    const normalized = normalizeMarks([...first, ...second], LINES);

    expect(normalized).toEqual([...first, ...second]);
  });

  it('normalizeMarks trims overlapping same-state marks instead of merging them', () => {
    const first = applyMarkState([], LINES, 1, 3, 'reviewed', context());
    const second = applyMarkState([], LINES, 3, 5, 'reviewed', context(10));
    const normalized = normalizeMarks([...first, ...second], LINES);

    expect(normalized).toEqual([
      expect.objectContaining({
        id: 'm1',
        startLine: 1,
        endLine: 3,
        state: 'reviewed',
        textHash: hashMarkedLines(LINES, 1, 3),
      }),
      expect.objectContaining({
        id: 'm10',
        startLine: 4,
        endLine: 5,
        state: 'reviewed',
        textHash: hashMarkedLines(LINES, 4, 5),
      }),
    ]);
  });
});
