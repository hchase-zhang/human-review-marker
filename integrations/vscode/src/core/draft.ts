import { applyTextChangesToMarks } from './changes';
import type { TextChange } from './changes';
import { applyMarkState, clearMarksInRange, cloneMark } from './marks';
import type { MarkOperationContext } from './marks';
import type { Mark, MarkState } from './types';

/**
 * In-memory mark state for a dirty document. `baseIds` snapshots the ids that
 * existed in the persisted marks file when the draft was created, and
 * `localIds` records ids created locally while the document stayed dirty.
 */
export interface MarkDraft {
  readonly marks: readonly Mark[];
  readonly baseIds: ReadonlySet<string>;
  readonly localIds: ReadonlySet<string>;
}

export function createMarkDraft(baselineMarks: readonly Mark[]): MarkDraft {
  return {
    marks: baselineMarks.map(cloneMark),
    baseIds: new Set(baselineMarks.map((mark) => mark.id)),
    localIds: new Set(),
  };
}

export function createMarkDraftWithChanges(
  baselineMarks: readonly Mark[],
  changes: readonly TextChange[],
  linesAfter: readonly string[],
): MarkDraft {
  return applyDraftChanges(createMarkDraft(baselineMarks), changes, linesAfter);
}

export function applyDraftChanges(
  draft: MarkDraft,
  changes: readonly TextChange[],
  linesAfter: readonly string[],
): MarkDraft {
  return {
    marks: applyTextChangesToMarks(draft.marks, changes, linesAfter),
    baseIds: draft.baseIds,
    localIds: draft.localIds,
  };
}

export function markRangeInDraft(
  draft: MarkDraft,
  lines: readonly string[],
  startLine: number,
  endLine: number,
  state: MarkState,
  context: MarkOperationContext,
): MarkDraft {
  const marks = applyMarkState(draft.marks, lines, startLine, endLine, state, context);
  return withRecordedLocalIds(draft, marks);
}

export function clearRangeInDraft(
  draft: MarkDraft,
  lines: readonly string[],
  startLine: number,
  endLine: number,
  newId: () => string,
): MarkDraft {
  const marks = clearMarksInRange(draft.marks, lines, startLine, endLine, newId);
  return withRecordedLocalIds(draft, marks);
}

export function clearAllInDraft(draft: MarkDraft): MarkDraft {
  return {
    marks: [],
    baseIds: draft.baseIds,
    localIds: draft.localIds,
  };
}

function withRecordedLocalIds(draft: MarkDraft, marks: readonly Mark[]): MarkDraft {
  const previousIds = new Set(draft.marks.map((mark) => mark.id));
  const newIds = marks.filter((mark) => !previousIds.has(mark.id)).map((mark) => mark.id);
  if (newIds.length === 0) {
    return { ...draft, marks };
  }
  const localIds = new Set(draft.localIds);
  for (const id of newIds) {
    localIds.add(id);
  }
  return { ...draft, marks, localIds };
}
