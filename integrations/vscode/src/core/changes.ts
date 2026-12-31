import { hashMarkedLines } from './hash';
import { cloneMark } from './marks';
import type { Mark } from './types';

/**
 * A text replacement in pre-change document coordinates (0-based).
 * Matches the shape of VS Code's TextDocumentContentChangeEvent.
 */
export interface TextChange {
  startLine: number;
  startCharacter: number;
  endLine: number;
  endCharacter: number;
  text: string;
}

const NEWLINE_PATTERN = /\r\n|\r|\n/g;

export function countNewlines(text: string): number {
  const matches = text.match(NEWLINE_PATTERN);
  return matches ? matches.length : 0;
}

function startsWithNewline(text: string): boolean {
  return text.startsWith('\n') || text.startsWith('\r');
}

function endsWithNewline(text: string): boolean {
  return text.endsWith('\n') || text.endsWith('\r');
}

/**
 * Apply document edits to marks.
 *
 * `changes` are interpreted against the document state before the batch of
 * edits (like VS Code's `contentChanges`); they are sorted and applied from the
 * end of the document towards the start.
 *
 * Rules:
 * - Edits entirely above or below a mark shift its line range by the
 *   resulting line delta.
 * - Whole-line insertions next to a mark keep the mark pointing at the same
 *   lines; for example, pressing Enter at the end of the last marked line adds
 *   an unmarked line after it.
 * - Any edit that touches a marked line removes the mark, except boundary
 *   cases where the marked lines themselves remain intact.
 * - After the geometric transform, every surviving mark is verified against
 *   `linesAfter` using its stored text hash. Any mark whose marked text no
 *   longer matches is removed.
 *
 * There is no stale/partial state: a changed mark simply returns to "no color".
 */
export function applyTextChangesToMarks(
  marks: readonly Mark[],
  changes: readonly TextChange[],
  linesAfter: readonly string[],
): Mark[] {
  if (changes.length === 0) {
    return marks.map(cloneMark);
  }

  const sortedChanges = [...changes].sort(compareChangesDescending);
  let current = marks.map(cloneMark);

  for (const change of sortedChanges) {
    const next: Mark[] = [];
    for (const mark of current) {
      const transformed = transformMark(mark, change);
      if (transformed) {
        next.push(transformed);
      }
    }
    current = next;
  }

  return current
    .filter(
      (mark) =>
        mark.startLine >= 0 &&
        mark.endLine >= mark.startLine &&
        mark.endLine < linesAfter.length &&
        hashMarkedLines(linesAfter, mark.startLine, mark.endLine) === mark.textHash,
    )
    .sort((a, b) => a.startLine - b.startLine);
}

function compareChangesDescending(a: TextChange, b: TextChange): number {
  return (
    b.startLine - a.startLine ||
    b.startCharacter - a.startCharacter ||
    b.endLine - a.endLine ||
    b.endCharacter - a.endCharacter
  );
}

function shiftMark(mark: Mark, lineDelta: number): Mark {
  if (lineDelta === 0) {
    return mark;
  }
  return { ...mark, startLine: mark.startLine + lineDelta, endLine: mark.endLine + lineDelta };
}

function transformMark(mark: Mark, change: TextChange): Mark | null {
  const {
    startLine: changeStartLine,
    startCharacter: changeStartCharacter,
    endLine: changeEndLine,
    endCharacter: changeEndCharacter,
    text,
  } = change;
  const { startLine: markStartLine, endLine: markEndLine } = mark;
  const newlineCount = countNewlines(text);
  const lineDelta = newlineCount - (changeEndLine - changeStartLine);

  // Pure insertion at (changeStartLine, changeStartCharacter).
  if (changeStartLine === changeEndLine && changeStartCharacter === changeEndCharacter) {
    if (text.length === 0) {
      return mark;
    }
    if (changeStartLine < markStartLine) {
      return shiftMark(mark, newlineCount);
    }
    if (changeStartLine > markEndLine) {
      return mark;
    }
    if (changeStartLine === markEndLine) {
      // Inserting whole lines before the first (or only) marked line.
      if (
        changeStartLine === markStartLine &&
        changeStartCharacter === 0 &&
        endsWithNewline(text)
      ) {
        return shiftMark(mark, newlineCount);
      }
      // Inserting new lines after the last marked line (at end of line).
      // If the insertion actually splits the marked line in the middle, hash
      // verification below removes the mark.
      if (startsWithNewline(text)) {
        return mark;
      }
      return null;
    }
    // markStartLine <= changeStartLine < markEndLine: insertion inside the marked block.
    if (
      changeStartLine === markStartLine &&
      changeStartCharacter === 0 &&
      endsWithNewline(text)
    ) {
      return shiftMark(mark, newlineCount);
    }
    return null;
  }

  // A non-empty range is replaced.
  if (changeStartLine < markStartLine) {
    if (changeEndLine < markStartLine) {
      return shiftMark(mark, lineDelta);
    }
    if (changeEndLine === markStartLine && changeEndCharacter === 0) {
      const keepsMarkedLineIntact =
        endsWithNewline(text) || (text.length === 0 && changeStartCharacter === 0);
      if (keepsMarkedLineIntact) {
        return shiftMark(mark, lineDelta);
      }
    }
    return null;
  }

  if (changeStartLine > markEndLine) {
    return mark;
  }

  // The replacement range starts on a marked line.
  if (
    changeStartLine === markEndLine &&
    changeEndLine > markEndLine &&
    startsWithNewline(text)
  ) {
    // Could be replacing the line break after the marked line while keeping
    // its content intact; hash verification decides.
    return mark;
  }
  return null;
}
