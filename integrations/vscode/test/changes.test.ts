import { describe, expect, it } from 'vitest';
import { applyTextChangesToMarks } from '../src/core/changes';
import type { TextChange } from '../src/core/changes';
import { applyMarkState } from '../src/core/marks';
import type { MarkOperationContext } from '../src/core/marks';
import type { Mark } from '../src/core/types';

const BASE = ['line0', 'line1', 'line2', 'line3', 'line4', 'line5', 'line6', 'line7'];

function context(): MarkOperationContext {
  let counter = 0;
  return {
    now: '2026-12-24T10:00:00.000Z',
    newId: () => `m${(counter += 1)}`,
  };
}

function reviewedMark(startLine: number, endLine: number, lines: readonly string[] = BASE): Mark[] {
  return applyMarkState([], lines, startLine, endLine, 'reviewed', context());
}

function questionMark(startLine: number, endLine: number, lines: readonly string[] = BASE): Mark[] {
  return applyMarkState([], lines, startLine, endLine, 'question', context());
}

function change(
  startLine: number,
  startCharacter: number,
  endLine: number,
  endCharacter: number,
  text: string,
): TextChange {
  return { startLine, startCharacter, endLine, endCharacter, text };
}

describe('applyTextChangesToMarks', () => {
  it('keeps marks unchanged when there are no changes', () => {
    const marks = reviewedMark(2, 4);
    expect(applyTextChangesToMarks(marks, [], BASE)).toEqual(marks);
  });

  it('shifts a mark down when whole lines are inserted above it', () => {
    const marks = reviewedMark(2, 4);
    const after = ['newA', 'newB', ...BASE];
    const result = applyTextChangesToMarks(marks, [change(0, 0, 0, 0, 'newA\nnewB\n')], after);

    expect(result).toEqual([expect.objectContaining({ id: 'm1', startLine: 4, endLine: 6, state: 'reviewed' })]);
  });

  it('shifts a mark down when a new line is added at the end of the preceding line', () => {
    const marks = reviewedMark(2, 4);
    const after = ['line0', 'line1', 'inserted', 'line2', 'line3', 'line4', 'line5', 'line6', 'line7'];
    const result = applyTextChangesToMarks(marks, [change(1, 5, 1, 5, '\ninserted')], after);

    expect(result).toEqual([expect.objectContaining({ id: 'm1', startLine: 3, endLine: 5 })]);
  });

  it('shifts a mark up when a whole unmarked line above is deleted', () => {
    const marks = reviewedMark(2, 4);
    const after = ['line1', 'line2', 'line3', 'line4', 'line5', 'line6', 'line7'];
    const result = applyTextChangesToMarks(marks, [change(0, 0, 1, 0, '')], after);

    expect(result).toEqual([expect.objectContaining({ id: 'm1', startLine: 1, endLine: 3 })]);
  });

  it('shifts a mark up when a block of unmarked lines above is deleted', () => {
    const marks = reviewedMark(3, 5);
    const after = ['line3', 'line4', 'line5', 'line6', 'line7'];
    const result = applyTextChangesToMarks(marks, [change(0, 0, 3, 0, '')], after);

    expect(result).toEqual([expect.objectContaining({ id: 'm1', startLine: 0, endLine: 2 })]);
  });

  it('removes a mark when a marked line is edited', () => {
    const marks = reviewedMark(2, 4);
    const after = ['line0', 'line1', 'line2', 'LINE3', 'line4', 'line5', 'line6', 'line7'];
    const result = applyTextChangesToMarks(marks, [change(3, 0, 3, 5, 'LINE3')], after);

    expect(result).toEqual([]);
  });

  it('invalidates only the edited block when adjacent same-state blocks are separate', () => {
    const first = applyMarkState([], BASE, 0, 1, 'reviewed', {
      now: '2026-12-24T10:00:00.000Z',
      newId: () => 'm1',
    });
    const second = applyMarkState(first, BASE, 2, 3, 'reviewed', {
      now: '2026-12-24T10:00:00.000Z',
      newId: () => 'm2',
    });
    const after = ['line0', 'EDITED', 'line2', 'line3', 'line4', 'line5', 'line6', 'line7'];
    const result = applyTextChangesToMarks(second, [change(1, 0, 1, 5, 'EDITED')], after);

    expect(result).toEqual([
      expect.objectContaining({ id: 'm2', startLine: 2, endLine: 3, state: 'reviewed' }),
    ]);
  });

  it('removes a mark when a single marked line is edited', () => {
    const marks = reviewedMark(3, 3);
    const after = [...BASE];
    after[3] = 'changed';
    const result = applyTextChangesToMarks(marks, [change(3, 0, 3, 5, 'changed')], after);

    expect(result).toEqual([]);
  });

  it('removes a question mark when its marked text changes', () => {
    const marks = questionMark(2, 3);
    const after = ['line0', 'line1', 'line2', 'LINE3', 'line4', 'line5', 'line6', 'line7'];
    const result = applyTextChangesToMarks(marks, [change(3, 0, 3, 5, 'LINE3')], after);

    expect(result).toEqual([]);
  });

  it('leaves a mark untouched when an unmarked line below is edited', () => {
    const marks = reviewedMark(2, 4);
    const after = [...BASE];
    after[6] = 'LINE6';
    const result = applyTextChangesToMarks(marks, [change(6, 0, 6, 5, 'LINE6')], after);

    expect(result).toEqual(marks);
  });

  it('leaves a mark untouched when an unmarked line above is edited without changing the line count', () => {
    const marks = reviewedMark(2, 4);
    const after = [...BASE];
    after[0] = 'LINE0';
    const result = applyTextChangesToMarks(marks, [change(0, 0, 0, 5, 'LINE0')], after);

    expect(result).toEqual(marks);
  });

  it('keeps a mark when new lines are typed after the end of its last line', () => {
    const marks = reviewedMark(2, 4);
    const after = ['line0', 'line1', 'line2', 'line3', 'line4', 'added', 'line5', 'line6', 'line7'];
    const result = applyTextChangesToMarks(marks, [change(4, 5, 4, 5, '\nadded')], after);

    expect(result).toEqual(marks);
  });

  it('keeps a single-line mark when Enter is pressed at the end of the line', () => {
    const marks = reviewedMark(3, 3);
    const after = ['line0', 'line1', 'line2', 'line3', '', 'line4', 'line5', 'line6', 'line7'];
    const result = applyTextChangesToMarks(marks, [change(3, 5, 3, 5, '\n')], after);

    expect(result).toEqual(marks);
  });

  it('removes a single-line mark when Enter splits the line in the middle', () => {
    const marks = reviewedMark(3, 3);
    const after = ['line0', 'line1', 'line2', 'li', 'ne3', 'line4', 'line5', 'line6', 'line7'];
    const result = applyTextChangesToMarks(marks, [change(3, 2, 3, 2, '\n')], after);

    expect(result).toEqual([]);
  });

  it('removes a mark when text is appended to its last line', () => {
    const marks = reviewedMark(2, 4);
    const after = [...BASE];
    after[4] = 'line4 more';
    const result = applyTextChangesToMarks(marks, [change(4, 5, 4, 5, ' more')], after);

    expect(result).toEqual([]);
  });

  it('removes a mark when Enter is pressed inside a multi-line mark', () => {
    const marks = reviewedMark(2, 4);
    const after = ['line0', 'line1', 'line2', 'li', 'ne3', 'line4', 'line5', 'line6', 'line7'];
    const result = applyTextChangesToMarks(marks, [change(3, 2, 3, 2, '\n')], after);

    expect(result).toEqual([]);
  });

  it('shifts a mark when Enter is pressed at the very start of its first line', () => {
    const marks = reviewedMark(2, 4);
    const after = ['line0', 'line1', '', 'line2', 'line3', 'line4', 'line5', 'line6', 'line7'];
    const result = applyTextChangesToMarks(marks, [change(2, 0, 2, 0, '\n')], after);

    expect(result).toEqual([expect.objectContaining({ id: 'm1', startLine: 3, endLine: 5 })]);
  });

  it('removes a mark when text is typed at the start of its first line', () => {
    const marks = reviewedMark(2, 4);
    const after = [...BASE];
    after[2] = 'prefixline2';
    const result = applyTextChangesToMarks(marks, [change(2, 0, 2, 0, 'prefix')], after);

    expect(result).toEqual([]);
  });

  it('removes a mark when deletion merges unmarked line content into its first line', () => {
    const marks = reviewedMark(2, 4);
    const after = ['line0', 'liline2', 'line3', 'line4', 'line5', 'line6', 'line7'];
    const result = applyTextChangesToMarks(marks, [change(1, 2, 2, 0, '')], after);

    expect(result).toEqual([]);
  });

  it('keeps a mark when following lines are replaced and the line break after the mark is preserved', () => {
    const marks = reviewedMark(2, 4);
    const after = ['line0', 'line1', 'line2', 'line3', 'line4', 'new', 'line6', 'line7'];
    const result = applyTextChangesToMarks(marks, [change(4, 5, 5, 5, '\nnew')], after);

    expect(result).toEqual(marks);
  });

  it('removes a mark when replacing from inside its last line truncates the line', () => {
    const marks = reviewedMark(2, 4);
    const after = ['line0', 'line1', 'line2', 'line3', 'li', 'new', 'line6', 'line7'];
    const result = applyTextChangesToMarks(marks, [change(4, 2, 5, 5, '\nnew')], after);

    expect(result).toEqual([]);
  });

  it('removes a mark when a full-document replacement overlaps it', () => {
    const marks = reviewedMark(2, 4);
    const after = ['completely', 'different'];
    const result = applyTextChangesToMarks(marks, [change(0, 0, 7, 5, 'completely\ndifferent')], after);

    expect(result).toEqual([]);
  });

  it('handles multiple changes in one batch (input order: top change first)', () => {
    const marks = [...reviewedMark(2, 4), ...questionMark(6, 6).map((m) => ({ ...m, id: 'q1' }))];
    const after = ['new', 'line0', 'line1', 'line2', 'line3', 'line4', 'line5', 'LINE6', 'line7'];
    const result = applyTextChangesToMarks(
      marks,
      [change(0, 0, 0, 0, 'new\n'), change(6, 0, 6, 5, 'LINE6')],
      after,
    );

    expect(result).toEqual([expect.objectContaining({ id: 'm1', startLine: 3, endLine: 5, state: 'reviewed' })]);
  });

  it('handles two insertions above a mark in one batch', () => {
    const marks = reviewedMark(2, 4);
    const after = ['a', 'line0', 'b', 'line1', 'line2', 'line3', 'line4', 'line5', 'line6', 'line7'];
    const result = applyTextChangesToMarks(
      marks,
      [change(0, 0, 0, 0, 'a\n'), change(1, 0, 1, 0, 'b\n')],
      after,
    );

    expect(result).toEqual([expect.objectContaining({ id: 'm1', startLine: 4, endLine: 6 })]);
  });

  it('removes only the affected mark when there are several marks', () => {
    const marks = [
      ...reviewedMark(1, 1).map((mark) => ({ ...mark, id: 'r1' })),
      ...reviewedMark(3, 3).map((mark) => ({ ...mark, id: 'r2' })),
      ...reviewedMark(5, 5).map((mark) => ({ ...mark, id: 'r3' })),
    ];
    const after = [...BASE];
    after[3] = 'LINE3';
    const result = applyTextChangesToMarks(marks, [change(3, 0, 3, 5, 'LINE3')], after);

    expect(result).toEqual([
      expect.objectContaining({ id: 'r1', startLine: 1, endLine: 1 }),
      expect.objectContaining({ id: 'r3', startLine: 5, endLine: 5 }),
    ]);
  });

  it('drops marks whose recorded range ends up outside the document', () => {
    const marks = reviewedMark(6, 7);
    const after = ['line0'];
    const result = applyTextChangesToMarks(marks, [change(1, 0, 7, 5, '')], after);

    expect(result).toEqual([]);
  });
});
