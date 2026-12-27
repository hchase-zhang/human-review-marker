import { resolveDocumentState } from './document-state';
import { MARKS_DIRECTORY } from './types';

export interface OpenSourceDocumentSnapshot {
  isDirty: boolean;
  bufferText: string;
  sourceText: string;
}

export interface StaleMarkCleanupInput {
  relativePath: string;
  hasMarks: boolean;
  document?: OpenSourceDocumentSnapshot;
}

export function isMarksStoragePath(relativePath: string): boolean {
  return relativePath === MARKS_DIRECTORY || relativePath.startsWith(`${MARKS_DIRECTORY}/`);
}

/** True when `filePath` equals `basePath` or is nested under that directory. */
export function isPathAtOrUnder(filePath: string, basePath: string): boolean {
  return filePath === basePath || filePath.startsWith(`${basePath}/`);
}

/** Returns the new path when `relativePath` equals or is nested under `oldRelativePath`. */
export function mapRelativePathUnderRename(
  relativePath: string,
  oldRelativePath: string,
  newRelativePath: string,
): string | undefined {
  if (relativePath === oldRelativePath) {
    return newRelativePath;
  }
  if (relativePath.startsWith(`${oldRelativePath}/`)) {
    return `${newRelativePath}/${relativePath.slice(oldRelativePath.length + 1)}`;
  }
  return undefined;
}

/**
 * Decides whether stale marks for a source file should be pruned in place after
 * the file changed on disk. Files without marks and marks storage files are
 * skipped; an open document must be clean so unsaved edits keep the marks
 * frozen until the document returns to the clean state.
 */
export function shouldPruneStaleMarks(input: StaleMarkCleanupInput): boolean {
  if (isMarksStoragePath(input.relativePath) || !input.hasMarks) {
    return false;
  }
  if (!input.document) {
    return true;
  }
  return (
    resolveDocumentState(
      input.document.isDirty,
      input.document.bufferText,
      input.document.sourceText,
    ) === 'clean'
  );
}
