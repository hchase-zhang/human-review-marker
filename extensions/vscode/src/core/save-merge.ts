import type { MarkDraft } from './draft';
import { normalizeMarks, validateMarksAgainstLines } from './marks';
import type { Mark } from './types';

/**
 * Merges an in-memory mark draft into the latest persisted marks when its
 * document is saved and returns to the clean state.
 *
 * - Draft marks survive when their id still exists in the latest marks file or
 *   was created locally during the dirty session; their line numbers come from
 *   the draft and must match the saved source lines.
 * - A mark partially cropped by another IDE is replaced by fresh ids, so its
 *   original id disappears from the latest marks file and the surviving cropped
 *   pieces are treated as other-IDE additions below.
 * - Marks added by other IDEs (ids in neither baseIds nor localIds) are kept
 *   when they still match the saved source lines.
 * - Marks deleted elsewhere stay deleted, and marks whose text was changed are
 *   dropped.
 */
export function mergeMarksOnSave(
  latestMarks: readonly Mark[],
  draft: MarkDraft,
  savedLines: readonly string[],
): Mark[] {
  const latestIds = new Set(latestMarks.map((mark) => mark.id));
  const survivingDraftMarks = draft.marks.filter(
    (mark) => latestIds.has(mark.id) || draft.localIds.has(mark.id),
  );
  const otherIdeMarks = latestMarks.filter(
    (mark) => !draft.baseIds.has(mark.id) && !draft.localIds.has(mark.id),
  );
  const validMarks = [
    ...validateMarksAgainstLines(survivingDraftMarks, savedLines),
    ...validateMarksAgainstLines(otherIdeMarks, savedLines),
  ];
  return normalizeMarks(validMarks, savedLines);
}
