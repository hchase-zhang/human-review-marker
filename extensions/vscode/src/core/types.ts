export const MARKS_FILE_VERSION = 1 as const;

/** IDE-neutral directory in the workspace folder that holds local review marks. */
export const MARKS_DIRECTORY = '.human-review-marker';

/** Workspace-folder-relative path of the marks file, using POSIX separators. */
export const MARKS_FILE_RELATIVE_PATH = `${MARKS_DIRECTORY}/marks.json`;

export type MarkState = 'reviewed' | 'question';

export function isMarkState(value: unknown): value is MarkState {
  return value === 'reviewed' || value === 'question';
}

export interface Mark {
  /** Stable unique identifier of this mark. */
  id: string;
  /** 0-based first line (inclusive). */
  startLine: number;
  /** 0-based last line (inclusive). */
  endLine: number;
  state: MarkState;
  /** SHA-256 of the marked lines joined with "\n" (no trailing newline). */
  textHash: string;
  /** ISO timestamp of when the mark was created or last changed. */
  markedAt: string;
}

export interface FileMarks {
  marks: Mark[];
}

export interface MarksFile {
  version: typeof MARKS_FILE_VERSION;
  files: Record<string, FileMarks>;
}
