import { describe, expect, it } from 'vitest';
import { hashMarkedLines } from '../src/core/hash';
import {
  clearAllInDraft,
  clearRangeInDraft,
  createMarkDraft,
  createMarkDraftWithChanges,
  markRangeInDraft,
} from '../src/core/draft';
import type { MarkDraft } from '../src/core/draft';
import { applyMarkState } from '../src/core/marks';
import type { MarkOperationContext } from '../src/core/marks';
import { mergeMarksOnSave } from '../src/core/save-merge';
import type { Mark } from '../src/core/types';

const LINES = ['zero', 'one', 'two', 'three', 'four', 'five'];

function context(next = 1, now = '2026-12-27T10:00:00.000Z'): MarkOperationContext {
  let counter = next;
  return {
    now,
    newId: () => `m${counter++}`,
  };
}

function makeMark(id: string, startLine: number, endLine: number, lines: readonly string[] = LINES): Mark {
  return {
    id,
    startLine,
    endLine,
    state: 'reviewed',
    textHash: hashMarkedLines(lines, startLine, endLine),
    markedAt: '2026-12-27T10:00:00.000Z',
  };
}

describe('mergeMarksOnSave', () => {
  it('does not revive a mark deleted by another IDE', () => {
    const baseline = applyMarkState([], LINES, 1, 2, 'reviewed', context());
    const draft = createMarkDraft(baseline);

    const merged = mergeMarksOnSave([], draft, LINES);

    expect(merged).toEqual([]);
  });

  it('applies local line shifts from the draft to marks that still exist on disk', () => {
    const baseline = applyMarkState([], LINES, 2, 3, 'reviewed', context());
    const shiftedLines = ['inserted', ...LINES];
    const draft = createMarkDraftWithChanges(
      baseline,
      [{ startLine: 0, startCharacter: 0, endLine: 0, endCharacter: 0, text: 'inserted\n' }],
      shiftedLines,
    );

    const merged = mergeMarksOnSave(baseline, draft, shiftedLines);

    expect(merged).toEqual([
      {
        id: 'm1',
        startLine: 3,
        endLine: 4,
        state: 'reviewed',
        textHash: hashMarkedLines(shiftedLines, 3, 4),
        markedAt: '2026-12-27T10:00:00.000Z',
      },
    ]);
  });

  it('writes marks created locally while the document was dirty', () => {
    const baseline = applyMarkState([], LINES, 0, 0, 'reviewed', context());
    const draft = markRangeInDraft(createMarkDraft(baseline), LINES, 3, 4, 'question', context(10));

    const merged = mergeMarksOnSave(baseline, draft, LINES);

    expect(merged).toEqual([
      expect.objectContaining({ id: 'm1', startLine: 0, endLine: 0, state: 'reviewed' }),
      expect.objectContaining({ id: 'm10', startLine: 3, endLine: 4, state: 'question' }),
    ]);
  });

  it('keeps marks added by another IDE when they match the saved source lines', () => {
    const baseline = applyMarkState([], LINES, 0, 0, 'reviewed', context());
    const otherIdeMark = makeMark('other', 4, 5, LINES);
    const draft = createMarkDraft(baseline);

    const merged = mergeMarksOnSave([...baseline, otherIdeMark], draft, LINES);

    expect(merged).toEqual([...baseline, otherIdeMark]);
  });

  it('drops marks added by another IDE whose text no longer matches the saved lines', () => {
    const baseline = applyMarkState([], LINES, 0, 0, 'reviewed', context());
    const otherIdeMark = makeMark('other', 4, 5, LINES);
    const changedLines = [...LINES];
    changedLines[5] = 'five changed';

    const merged = mergeMarksOnSave([...baseline, otherIdeMark], draftWithBaseline(baseline), changedLines);

    expect(merged.some((mark) => mark.id === 'other')).toBe(false);
  });

  it('drops local marks whose recorded text was changed before saving', () => {
    const baseline = applyMarkState([], LINES, 0, 0, 'reviewed', context());
    const draft = markRangeInDraft(createMarkDraft(baseline), LINES, 3, 3, 'question', context(10));
    const changedLines = [...LINES];
    changedLines[3] = 'three changed';

    const merged = mergeMarksOnSave(baseline, draft, changedLines);

    expect(merged).toEqual([baseline[0]]);
  });

  it('does not write back marks cleared locally while keeping other IDE additions', () => {
    const baseline = applyMarkState([], LINES, 1, 2, 'reviewed', context());
    const otherIdeMark = makeMark('other', 4, 4, LINES);
    const clearedDraft = clearAllInDraft(createMarkDraft(baseline));

    const merged = mergeMarksOnSave([...baseline, otherIdeMark], clearedDraft, LINES);

    expect(merged).toEqual([otherIdeMark]);
  });

  it('does not treat base marks invalidated in the draft as other-IDE additions', () => {
    const baseline = applyMarkState([], LINES, 1, 2, 'reviewed', context());
    const changedLines = [...LINES];
    changedLines[2] = 'two changed';
    const draft = createMarkDraftWithChanges(
      baseline,
      [{ startLine: 2, startCharacter: 0, endLine: 2, endCharacter: 3, text: 'two changed' }],
      changedLines,
    );

    const merged = mergeMarksOnSave(baseline, draft, changedLines);

    expect(merged).toEqual([]);
  });

  it('keeps new ids produced when clearing part of a baseline mark while dirty', () => {
    const baseline = applyMarkState([], LINES, 1, 4, 'reviewed', context());
    const splitDraft = clearRangeInDraft(createMarkDraft(baseline), LINES, 2, 2, () => 'split');

    const merged = mergeMarksOnSave(baseline, splitDraft, LINES);

    expect(merged).toEqual([
      expect.objectContaining({ id: 'm1', startLine: 1, endLine: 1 }),
      expect.objectContaining({ id: 'split', startLine: 3, endLine: 4 }),
    ]);
  });

  it('normalizes overlaps between draft marks and other-IDE marks', () => {
    const baseline = applyMarkState([], LINES, 0, 1, 'reviewed', context());
    const draft = createMarkDraft(baseline);
    const overlappingOther: Mark = makeMark('other', 1, 3, LINES);

    const merged = mergeMarksOnSave([...baseline, overlappingOther], draft, LINES);

    expect(merged).toEqual([
      expect.objectContaining({ id: 'm1', startLine: 0, endLine: 1 }),
      expect.objectContaining({
        id: 'other',
        startLine: 2,
        endLine: 3,
        textHash: hashMarkedLines(LINES, 2, 3),
      }),
    ]);
  });
});

function draftWithBaseline(baseline: readonly Mark[]): MarkDraft {
  return createMarkDraft(baseline);
}
