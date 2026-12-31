import { describe, expect, it } from 'vitest';
import { hashMarkedLines } from '../src/core/hash';
import {
  applyDraftChanges,
  clearAllInDraft,
  clearRangeInDraft,
  createMarkDraft,
  createMarkDraftWithChanges,
  markRangeInDraft,
} from '../src/core/draft';
import { applyMarkState } from '../src/core/marks';
import type { MarkOperationContext } from '../src/core/marks';
import type { Mark } from '../src/core/types';

const LINES = ['zero', 'one', 'two', 'three', 'four', 'five'];

function context(next = 1, now = '2026-12-27T10:00:00.000Z'): MarkOperationContext {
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

describe('createMarkDraft', () => {
  it('copies baseline marks and records their ids in baseIds with empty localIds', () => {
    const baseline = applyMarkState([], LINES, 1, 2, 'reviewed', context());

    const draft = createMarkDraft(baseline);

    expect(draft.marks).toEqual(baseline);
    expect(draft.marks).not.toBe(baseline);
    expect([...draft.baseIds]).toEqual(['m1']);
    expect([...draft.localIds]).toEqual([]);
  });

  it('creates a draft from a clean-to-dirty text change', () => {
    const baseline = applyMarkState([], LINES, 2, 3, 'reviewed', context());

    const draft = createMarkDraftWithChanges(
      baseline,
      [{ startLine: 0, startCharacter: 0, endLine: 0, endCharacter: 0, text: '// top\n' }],
      ['// top', ...LINES],
    );

    expect(draft.marks).toEqual([
      expect.objectContaining({ id: 'm1', startLine: 3, endLine: 4 }),
    ]);
    expect([...draft.baseIds]).toEqual(['m1']);
    expect([...draft.localIds]).toEqual([]);
  });
});

describe('applyDraftChanges', () => {
  it('shifts marks when lines are inserted above and keeps baseIds', () => {
    const baseline = applyMarkState([], LINES, 2, 3, 'reviewed', context());
    const draft = createMarkDraft(baseline);
    const linesAfter = ['// inserted', ...LINES];

    const updated = applyDraftChanges(
      draft,
      [{ startLine: 0, startCharacter: 0, endLine: 0, endCharacter: 0, text: '// inserted\n' }],
      linesAfter,
    );

    expect(updated.marks).toEqual([
      expect.objectContaining({
        id: 'm1',
        startLine: 3,
        endLine: 4,
        textHash: hashMarkedLines(linesAfter, 3, 4),
      }),
    ]);
    expect([...updated.baseIds]).toEqual(['m1']);
    expect([...updated.localIds]).toEqual([]);
  });

  it('invalidates the whole mark block when an edit touches any marked line', () => {
    const baseline = applyMarkState([], LINES, 2, 3, 'reviewed', context());
    const draft = createMarkDraft(baseline);
    const linesAfter = [...LINES];
    linesAfter[3] = 'three changed';

    const updated = applyDraftChanges(
      draft,
      [{ startLine: 3, startCharacter: 0, endLine: 3, endCharacter: 5, text: 'three changed' }],
      linesAfter,
    );

    expect(updated.marks).toEqual([]);
    expect([...updated.baseIds]).toEqual(['m1']);
  });

  it('does not revive an invalidated mark when undo restores the original text', () => {
    const baseline = applyMarkState([], LINES, 2, 2, 'reviewed', context());
    const changed = applyDraftChanges(
      createMarkDraft(baseline),
      [{ startLine: 2, startCharacter: 0, endLine: 2, endCharacter: 3, text: 'TWO' }],
      ['zero', 'one', 'TWO', 'three', 'four', 'five'],
    );
    expect(changed.marks).toEqual([]);

    const undone = applyDraftChanges(
      changed,
      [{ startLine: 2, startCharacter: 0, endLine: 2, endCharacter: 3, text: 'two' }],
      LINES,
    );

    expect(undone.marks).toEqual([]);
    expect([...undone.baseIds]).toEqual(['m1']);
  });

  it('keeps shifting on redo after undo and edits on unmarked lines', () => {
    const baseline = applyMarkState([], LINES, 2, 2, 'reviewed', context());
    const shifted = applyDraftChanges(
      createMarkDraft(baseline),
      [{ startLine: 0, startCharacter: 0, endLine: 0, endCharacter: 0, text: '// top\n' }],
      ['// top', ...LINES],
    );
    const undone = applyDraftChanges(
      shifted,
      [{ startLine: 0, startCharacter: 0, endLine: 1, endCharacter: 0, text: '' }],
      LINES,
    );
    const redone = applyDraftChanges(
      undone,
      [{ startLine: 0, startCharacter: 0, endLine: 0, endCharacter: 0, text: '// top\n' }],
      ['// top', ...LINES],
    );

    expect(undone.marks).toEqual([expect.objectContaining({ id: 'm1', startLine: 2, endLine: 2 })]);
    expect(redone.marks).toEqual([expect.objectContaining({ id: 'm1', startLine: 3, endLine: 3 })]);
    expect([...redone.localIds]).toEqual([]);
  });
});

describe('markRangeInDraft', () => {
  it('records newly created mark ids in localIds', () => {
    const draft = createMarkDraft([]);

    const updated = markRangeInDraft(draft, LINES, 1, 2, 'reviewed', context(5));

    expect(updated.marks).toEqual([expect.objectContaining({ id: 'm5', startLine: 1, endLine: 2 })]);
    expect([...updated.baseIds]).toEqual([]);
    expect([...updated.localIds]).toEqual(['m5']);
  });

  it('keeps baseline mark ids as base ids and records additional split ids as local', () => {
    const baseline = applyMarkState([], LINES, 1, 4, 'reviewed', context());
    const draft = createMarkDraft(baseline);

    const updated = markRangeInDraft(draft, LINES, 2, 3, 'question', context(10));

    expect(updated.marks).toEqual([
      expect.objectContaining({ startLine: 1, endLine: 1, state: 'reviewed' }),
      expect.objectContaining({ startLine: 2, endLine: 3, state: 'question' }),
      expect.objectContaining({ startLine: 4, endLine: 4, state: 'reviewed' }),
    ]);
    const survivingIds = updated.marks.map((mark) => mark.id);
    expect(survivingIds.every((id) => id !== 'm1')).toBe(true);
    expect(new Set(survivingIds).size).toBe(3);
    expect([...updated.baseIds]).toEqual(['m1']);
    expect([...updated.localIds].sort()).toEqual(['m10', 'm11', 'm12']);
  });

  it('does not add local ids when the marked range is already covered by the same state', () => {
    const baseline = applyMarkState([], LINES, 1, 3, 'reviewed', context());
    const draft = createMarkDraft(baseline);

    const updated = markRangeInDraft(draft, LINES, 2, 2, 'reviewed', context(10));

    expect(updated.marks).toEqual(baseline);
    expect([...updated.localIds]).toEqual([]);
  });
});

describe('clearRangeInDraft', () => {
  it('assigns fresh local ids to both surviving pieces when splitting a baseline mark', () => {
    const baseline = applyMarkState([], LINES, 1, 4, 'reviewed', context());
    const draft = createMarkDraft(baseline);

    const updated = clearRangeInDraft(draft, LINES, 2, 2, idGenerator(10));

    expect(updated.marks).toEqual([
      expect.objectContaining({ id: 'c10', startLine: 1, endLine: 1 }),
      expect.objectContaining({ id: 'c11', startLine: 3, endLine: 4 }),
    ]);
    expect(updated.marks.every((mark) => mark.id !== 'm1')).toBe(true);
    expect([...updated.baseIds]).toEqual(['m1']);
    expect([...updated.localIds].sort()).toEqual(['c10', 'c11']);
  });

  it('removes a local mark without touching baseIds', () => {
    const baseline = applyMarkState([], LINES, 1, 2, 'reviewed', context());
    const withLocal = markRangeInDraft(createMarkDraft(baseline), LINES, 4, 4, 'question', context(10));

    const updated = clearRangeInDraft(withLocal, LINES, 4, 4, idGenerator(20));

    expect(updated.marks).toEqual([expect.objectContaining({ id: 'm1', startLine: 1, endLine: 2 })]);
    expect([...updated.baseIds]).toEqual(['m1']);
  });
});

describe('clearAllInDraft', () => {
  it('drops all marks while keeping the base ids', () => {
    const baseline = applyMarkState([], LINES, 1, 2, 'reviewed', context());
    const withLocal: Mark[] = markRangeInDraft(createMarkDraft(baseline), LINES, 4, 4, 'question', context(10))
      .marks as Mark[];

    const cleared = clearAllInDraft(createMarkDraft(withLocal));

    expect(cleared.marks).toEqual([]);
    expect([...cleared.baseIds].sort()).toEqual(['m1', 'm10']);
  });
});
