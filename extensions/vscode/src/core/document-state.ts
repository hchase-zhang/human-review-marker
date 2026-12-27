import type { TextChange } from './changes';

export type DocumentState = 'clean' | 'dirty';

/**
 * Normalizes the parts of text that differ between a buffer and its file on
 * disk without changing the reviewed content: a leading byte order mark and
 * line ending styles.
 */
export function normalizeTextForComparison(text: string): string {
  const withoutBom = text.startsWith('\uFEFF') ? text.slice(1) : text;
  return withoutBom.replace(/\r\n|\r/g, '\n');
}

/**
 * A document is clean only when the editor has no unsaved changes and the
 * buffer content matches the persisted source file after normalization.
 */
export function resolveDocumentState(
  isDirty: boolean,
  bufferText: string,
  sourceText: string,
): DocumentState {
  if (isDirty) {
    return 'dirty';
  }
  return normalizeTextForComparison(bufferText) === normalizeTextForComparison(sourceText)
    ? 'clean'
    : 'dirty';
}

/** Splits source file text into the same line array an editor document exposes. */
export function splitSourceTextLines(sourceText: string): string[] {
  return normalizeTextForComparison(sourceText).split('\n');
}

const MAX_LCS_MATRIX_CELLS = 1_000_000;

type LineDiffOperation =
  | { kind: 'keep'; line: string }
  | { kind: 'insert'; line: string }
  | { kind: 'delete'; line: string };

/**
 * Computes whole-line text changes that transform `beforeLines` into
 * `afterLines`. Both arrays are line arrays without line endings, matching
 * `splitSourceTextLines` and document line text. Adjacent non-matching lines
 * are grouped into a single replacement hunk, and very large differing regions
 * fall back to one replacement hunk so the diff stays bounded in time and
 * memory.
 */
export function computeLineChanges(
  beforeLines: readonly string[],
  afterLines: readonly string[],
): TextChange[] {
  const minimumLength = Math.min(beforeLines.length, afterLines.length);
  let prefixLength = 0;
  while (prefixLength < minimumLength && beforeLines[prefixLength] === afterLines[prefixLength]) {
    prefixLength += 1;
  }

  let suffixLength = 0;
  while (
    suffixLength < minimumLength - prefixLength &&
    beforeLines[beforeLines.length - 1 - suffixLength] ===
      afterLines[afterLines.length - 1 - suffixLength]
  ) {
    suffixLength += 1;
  }

  const beforeMiddle = beforeLines.slice(prefixLength, beforeLines.length - suffixLength);
  const afterMiddle = afterLines.slice(prefixLength, afterLines.length - suffixLength);
  const operations = diffMiddleLineOperations(beforeMiddle, afterMiddle);

  const changes: TextChange[] = [];
  let nextBeforeLine = prefixLength;
  let hunkStartLine = prefixLength;
  let removedCount = 0;
  let insertedLines: string[] = [];

  const flushHunk = () => {
    if (removedCount === 0 && insertedLines.length === 0) {
      return;
    }
    changes.push({
      startLine: hunkStartLine,
      startCharacter: 0,
      endLine: hunkStartLine + removedCount,
      endCharacter: 0,
      text: insertedLines.length === 0 ? '' : `${insertedLines.join('\n')}\n`,
    });
    removedCount = 0;
    insertedLines = [];
  };

  for (const operation of operations) {
    if (operation.kind === 'keep') {
      flushHunk();
      nextBeforeLine += 1;
      hunkStartLine = nextBeforeLine;
      continue;
    }
    if (operation.kind === 'delete') {
      removedCount += 1;
      nextBeforeLine += 1;
    } else {
      insertedLines.push(operation.line);
    }
  }
  flushHunk();

  return changes;
}

function diffMiddleLineOperations(
  beforeMiddle: readonly string[],
  afterMiddle: readonly string[],
): LineDiffOperation[] {
  const beforeCount = beforeMiddle.length;
  const afterCount = afterMiddle.length;
  if (beforeCount === 0) {
    return afterMiddle.map((line) => ({ kind: 'insert', line }));
  }
  if (afterCount === 0) {
    return beforeMiddle.map((line) => ({ kind: 'delete', line }));
  }
  if (beforeCount * afterCount > MAX_LCS_MATRIX_CELLS) {
    return [
      ...beforeMiddle.map((line): LineDiffOperation => ({ kind: 'delete', line })),
      ...afterMiddle.map((line): LineDiffOperation => ({ kind: 'insert', line })),
    ];
  }

  const rowWidth = afterCount + 1;
  const lcsLengths = new Uint32Array((beforeCount + 1) * rowWidth);
  for (let beforeIndex = beforeCount - 1; beforeIndex >= 0; beforeIndex -= 1) {
    for (let afterIndex = afterCount - 1; afterIndex >= 0; afterIndex -= 1) {
      lcsLengths[beforeIndex * rowWidth + afterIndex] =
        beforeMiddle[beforeIndex] === afterMiddle[afterIndex]
          ? lcsLengths[(beforeIndex + 1) * rowWidth + (afterIndex + 1)] + 1
          : Math.max(
              lcsLengths[(beforeIndex + 1) * rowWidth + afterIndex],
              lcsLengths[beforeIndex * rowWidth + (afterIndex + 1)],
            );
    }
  }

  const operations: LineDiffOperation[] = [];
  let beforeIndex = 0;
  let afterIndex = 0;
  while (beforeIndex < beforeCount || afterIndex < afterCount) {
    if (
      beforeIndex < beforeCount &&
      afterIndex < afterCount &&
      beforeMiddle[beforeIndex] === afterMiddle[afterIndex]
    ) {
      operations.push({ kind: 'keep', line: beforeMiddle[beforeIndex] });
      beforeIndex += 1;
      afterIndex += 1;
    } else if (
      beforeIndex < beforeCount &&
      (afterIndex === afterCount ||
        lcsLengths[(beforeIndex + 1) * rowWidth + afterIndex] >=
          lcsLengths[beforeIndex * rowWidth + (afterIndex + 1)])
    ) {
      operations.push({ kind: 'delete', line: beforeMiddle[beforeIndex] });
      beforeIndex += 1;
    } else {
      operations.push({ kind: 'insert', line: afterMiddle[afterIndex] });
      afterIndex += 1;
    }
  }
  return operations;
}
