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
