import { hashMarkedLines } from './hash';
import type { Mark, MarkState } from './types';

export interface MarkOperationContext {
  /** ISO timestamp to use for newly created marks. */
  now: string;
  /** Generates a unique id for newly created marks. */
  newId: () => string;
}

export function cloneMark(mark: Mark): Mark {
  return { ...mark };
}

export function isRangeFullyCoveredByState(
  marks: readonly Mark[],
  startLine: number,
  endLine: number,
  state: MarkState,
): boolean {
  let cursor = startLine;
  for (const mark of marks) {
    if (mark.endLine < cursor) {
      continue;
    }
    if (mark.startLine > endLine) {
      break;
    }
    if (mark.startLine > cursor) {
      return false;
    }
    if (mark.state !== state) {
      return false;
    }
    cursor = Math.max(cursor, mark.endLine + 1);
    if (cursor > endLine) {
      return true;
    }
  }
  return false;
}

/**
 * Sort marks, merge adjacent marks of the same state, and recompute hashes only
 * for marks whose ranges changed during normalization. Hashes of unchanged
 * marks are preserved so stale marks are never laundered into fresh hashes.
 * Overlapping marks are resolved defensively (kept marks win over later ones).
 */
export function normalizeMarks(marks: readonly Mark[], lines: readonly string[]): Mark[] {
  const valid = marks.filter(
    (mark) => mark.startLine >= 0 && mark.endLine >= mark.startLine && mark.endLine < lines.length,
  );
  const sorted = [...valid].sort((a, b) => a.startLine - b.startLine || a.endLine - b.endLine);
  const merged: { mark: Mark; needsHash: boolean }[] = [];

  for (const mark of sorted) {
    const last = merged[merged.length - 1];
    if (!last) {
      merged.push({ mark: { ...mark }, needsHash: false });
      continue;
    }

    const lastMark = last.mark;
    if (mark.startLine <= lastMark.endLine) {
      if (mark.state !== lastMark.state) {
        const trimmedStart = lastMark.endLine + 1;
        if (trimmedStart <= mark.endLine) {
          merged.push({
            mark: { ...mark, startLine: trimmedStart },
            needsHash: true,
          });
        }
        continue;
      }
      if (mark.endLine > lastMark.endLine) {
        lastMark.endLine = mark.endLine;
        last.needsHash = true;
      }
      lastMark.markedAt = earlierTimestamp(lastMark.markedAt, mark.markedAt);
      continue;
    }

    if (mark.startLine === lastMark.endLine + 1 && mark.state === lastMark.state) {
      lastMark.endLine = mark.endLine;
      last.needsHash = true;
      lastMark.markedAt = earlierTimestamp(lastMark.markedAt, mark.markedAt);
      continue;
    }

    merged.push({ mark: { ...mark }, needsHash: false });
  }

  return merged.map(({ mark, needsHash }) => {
    if (needsHash) {
      mark.textHash = hashMarkedLines(lines, mark.startLine, mark.endLine);
    }
    return mark;
  });
}

interface CroppedMarks {
  /** Marks outside the range plus the surviving left/right pieces inside it. */
  pieces: Mark[];
  /** True when at least one mark intersected the range. */
  intersected: boolean;
}

/**
 * Crop every mark intersecting [startLine, endLine] so that the range itself
 * becomes unmarked. Marks completely outside the range are cloned unchanged.
 * When a mark spans both sides of the range it is split into two marks with
 * distinct ids; each cropped piece gets a fresh hash for its new range.
 */
function cropMarksAroundRange(
  marks: readonly Mark[],
  lines: readonly string[],
  startLine: number,
  endLine: number,
  newId: () => string,
): CroppedMarks {
  const pieces: Mark[] = [];
  let intersected = false;

  for (const mark of marks) {
    if (mark.endLine < startLine || mark.startLine > endLine) {
      pieces.push(cloneMark(mark));
      continue;
    }

    intersected = true;
    const hasLeftPiece = mark.startLine < startLine;
    const hasRightPiece = mark.endLine > endLine;

    if (hasLeftPiece) {
      const leftEnd = startLine - 1;
      pieces.push({
        ...mark,
        endLine: leftEnd,
        textHash: hashMarkedLines(lines, mark.startLine, leftEnd),
      });
    }

    if (hasRightPiece) {
      const rightStart = endLine + 1;
      pieces.push({
        ...mark,
        id: hasLeftPiece ? newId() : mark.id,
        startLine: rightStart,
        textHash: hashMarkedLines(lines, rightStart, mark.endLine),
      });
    }
  }

  return { pieces, intersected };
}

/**
 * Mark a line range with `state`.
 *
 * - Stale marks (whose recorded text hash no longer matches `lines`) are
 *   dropped before applying the change; existing marks are never refreshed.
 * - The whole range gets `state`, replacing/cropping marks of the other state
 *   inside the range and merging adjacent marks of the same state.
 * - Re-marking a range that is already entirely `state` is a no-op (existing
 *   mark ids and timestamps are preserved).
 * - Removing marks is done separately with {@link clearMarksInRange}.
 */
export function applyMarkState(
  marks: readonly Mark[],
  lines: readonly string[],
  startLine: number,
  endLine: number,
  state: MarkState,
  context: MarkOperationContext,
): Mark[] {
  if (lines.length === 0) {
    return [];
  }

  const validMarks = validateMarksAgainstLines(marks, lines);
  const start = Math.max(0, startLine);
  const end = Math.min(lines.length - 1, endLine);
  if (start > end) {
    return validMarks;
  }

  if (isRangeFullyCoveredByState(validMarks, start, end, state)) {
    return validMarks;
  }

  const { pieces } = cropMarksAroundRange(
    validMarks,
    lines,
    start,
    end,
    () => context.newId(),
  );

  pieces.push({
    id: context.newId(),
    startLine: start,
    endLine: end,
    state,
    textHash: hashMarkedLines(lines, start, end),
    markedAt: context.now,
  });

  return normalizeMarks(pieces, lines);
}

/**
 * Remove all marks (of either state) intersecting a line range.
 *
 * Stale marks (whose recorded text hash no longer matches `lines`) are dropped
 * before applying the change. Marks fully inside the range are deleted; marks
 * extending outside are cropped. A mark spanning the cleared range is split
 * into two marks with distinct ids. Ranges with no intersecting marks return
 * the remaining valid marks unchanged.
 */
export function clearMarksInRange(
  marks: readonly Mark[],
  lines: readonly string[],
  startLine: number,
  endLine: number,
  newId: () => string,
): Mark[] {
  if (lines.length === 0) {
    return [];
  }

  const validMarks = validateMarksAgainstLines(marks, lines);
  const start = Math.max(0, startLine);
  const end = Math.min(lines.length - 1, endLine);
  if (start > end) {
    return validMarks;
  }

  const { pieces, intersected } = cropMarksAroundRange(validMarks, lines, start, end, newId);

  if (!intersected) {
    return validMarks;
  }

  return normalizeMarks(pieces, lines);
}

/**
 * Keep only marks whose line range still exists and whose recorded text hash
 * matches the current document lines.
 */
export function validateMarksAgainstLines(marks: readonly Mark[], lines: readonly string[]): Mark[] {
  return marks
    .filter(
      (mark) =>
        mark.startLine >= 0 &&
        mark.endLine >= mark.startLine &&
        mark.endLine < lines.length &&
        hashMarkedLines(lines, mark.startLine, mark.endLine) === mark.textHash,
    )
    .map(cloneMark);
}

export function marksEqual(a: readonly Mark[], b: readonly Mark[]): boolean {
  if (a.length !== b.length) {
    return false;
  }
  for (let index = 0; index < a.length; index += 1) {
    const left = a[index];
    const right = b[index];
    if (!left || !right) {
      return false;
    }
    if (
      left.id !== right.id ||
      left.startLine !== right.startLine ||
      left.endLine !== right.endLine ||
      left.state !== right.state ||
      left.textHash !== right.textHash ||
      left.markedAt !== right.markedAt
    ) {
      return false;
    }
  }
  return true;
}

function earlierTimestamp(a: string, b: string): string {
  return a <= b ? a : b;
}
