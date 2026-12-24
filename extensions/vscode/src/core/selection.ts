export interface LinePosition {
  line: number;
  character: number;
}

export interface SelectionLike {
  start: LinePosition;
  end: LinePosition;
}

export interface LineRange {
  startLine: number;
  endLine: number;
}

/**
 * Convert a text selection into an inclusive range of whole lines.
 *
 * Returns undefined for an empty selection (cursor without selected text).
 * A selection that ends at column 0 of a later line does not include that
 * trailing line, matching the usual "select lines" behavior of editors.
 */
export function selectionToLineRange(selection: SelectionLike): LineRange | undefined {
  let start = selection.start;
  let end = selection.end;

  if (start.line > end.line || (start.line === end.line && start.character > end.character)) {
    [start, end] = [end, start];
  }

  if (start.line === end.line && start.character === end.character) {
    return undefined;
  }

  let endLine = end.line;
  if (end.character === 0 && end.line > start.line) {
    endLine = end.line - 1;
  }

  if (endLine < start.line) {
    return undefined;
  }

  return { startLine: start.line, endLine };
}
