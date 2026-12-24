import { MARKS_FILE_VERSION, isMarkState } from './types';
import type { FileMarks, Mark, MarksFile } from './types';

const ALLOWED_ROOT_KEYS: ReadonlySet<string> = new Set(['version', 'files']);
const ALLOWED_FILE_ENTRY_KEYS: ReadonlySet<string> = new Set(['marks']);
const ALLOWED_MARK_KEYS: ReadonlySet<string> = new Set([
  'id',
  'startLine',
  'endLine',
  'state',
  'textHash',
  'markedAt',
]);
const TEXT_HASH_PATTERN = /^sha256:[0-9a-f]{64}$/;
const ISO_DATE_TIME_PATTERN =
  /^(\d{4})-(\d{2})-(\d{2})[Tt](\d{2}):(\d{2}):(\d{2})(?:\.\d+)?(?:[Zz]|([+-])(\d{2}):(\d{2}))$/;

export function createEmptyMarksFile(): MarksFile {
  return { version: MARKS_FILE_VERSION, files: {} };
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function hasOnlyKeys(record: Record<string, unknown>, allowed: ReadonlySet<string>): boolean {
  return Object.keys(record).every((key) => allowed.has(key));
}

function isLeapYear(year: number): boolean {
  return year % 4 === 0 && (year % 100 !== 0 || year % 400 === 0);
}

function daysInMonth(year: number, month: number): number {
  if (month === 2) {
    return isLeapYear(year) ? 29 : 28;
  }
  return month === 4 || month === 6 || month === 9 || month === 11 ? 30 : 31;
}

/** Validate an RFC 3339 date-time string as required by the JSON Schema. */
function isValidDateTime(value: string): boolean {
  const match = ISO_DATE_TIME_PATTERN.exec(value);
  if (!match) {
    return false;
  }
  const year = Number(match[1]);
  const month = Number(match[2]);
  const day = Number(match[3]);
  const hour = Number(match[4]);
  const minute = Number(match[5]);
  const second = Number(match[6]);
  const offsetHour = match[8] === undefined ? 0 : Number(match[8]);
  const offsetMinute = match[9] === undefined ? 0 : Number(match[9]);
  if (month < 1 || month > 12 || day < 1 || day > daysInMonth(year, month)) {
    return false;
  }
  if (hour > 23 || minute > 59 || second > 59) {
    return false;
  }
  return offsetHour <= 23 && offsetMinute <= 59;
}

/**
 * Parse a marks file. Throws if the root is invalid, contains unsupported
 * properties at the root, or has an unsupported version; malformed individual
 * file entries or marks are dropped silently.
 */
export function parseMarksFile(raw: string): MarksFile {
  let parsed: unknown;
  try {
    parsed = JSON.parse(raw);
  } catch (error) {
    throw new Error(`Marks file is not valid JSON: ${error instanceof Error ? error.message : String(error)}`);
  }

  if (!isRecord(parsed)) {
    throw new Error('Marks file root must be an object.');
  }
  if (!hasOnlyKeys(parsed, ALLOWED_ROOT_KEYS)) {
    throw new Error('Marks file contains unsupported properties.');
  }
  if (parsed.version !== MARKS_FILE_VERSION) {
    throw new Error(`Unsupported marks file version: ${String(parsed.version)}`);
  }
  if (!isRecord(parsed.files)) {
    throw new Error('Marks file "files" must be an object.');
  }

  const files: Record<string, FileMarks> = {};
  for (const [filePath, rawFile] of Object.entries(parsed.files)) {
    if (
      !isRecord(rawFile) ||
      !Array.isArray(rawFile.marks) ||
      !hasOnlyKeys(rawFile, ALLOWED_FILE_ENTRY_KEYS)
    ) {
      continue;
    }
    const marks = sanitizeMarks(rawFile.marks);
    if (marks.length > 0) {
      files[filePath] = { marks };
    }
  }

  return { version: MARKS_FILE_VERSION, files };
}

function sanitizeMarks(rawMarks: readonly unknown[]): Mark[] {
  const candidates: Mark[] = [];

  for (const raw of rawMarks) {
    if (!isRecord(raw) || !hasOnlyKeys(raw, ALLOWED_MARK_KEYS)) {
      continue;
    }
    const { id, startLine, endLine, state, textHash, markedAt } = raw;
    if (typeof id !== 'string' || id.length === 0) {
      continue;
    }
    if (typeof startLine !== 'number' || !Number.isInteger(startLine) || startLine < 0) {
      continue;
    }
    if (typeof endLine !== 'number' || !Number.isInteger(endLine) || endLine < startLine) {
      continue;
    }
    if (!isMarkState(state)) {
      continue;
    }
    if (
      typeof textHash !== 'string' ||
      !TEXT_HASH_PATTERN.test(textHash) ||
      typeof markedAt !== 'string' ||
      !isValidDateTime(markedAt)
    ) {
      continue;
    }
    candidates.push({ id, startLine, endLine, state, textHash, markedAt });
  }

  candidates.sort((a, b) => a.startLine - b.startLine || a.endLine - b.endLine);

  const result: Mark[] = [];
  for (const mark of candidates) {
    const last = result[result.length - 1];
    if (last && mark.startLine <= last.endLine) {
      continue;
    }
    result.push(mark);
  }
  return result;
}

/**
 * Serialize in a stable, diff-friendly form: sorted file keys, sorted marks,
 * two-space indentation, trailing newline.
 */
export function serializeMarksFile(file: MarksFile): string {
  const files: Record<string, FileMarks> = {};
  const paths = Object.keys(file.files).sort();

  for (const filePath of paths) {
    const entry = file.files[filePath];
    if (!entry || entry.marks.length === 0) {
      continue;
    }
    const marks = [...entry.marks]
      .sort((a, b) => a.startLine - b.startLine || a.endLine - b.endLine)
      .map((mark) => ({
        id: mark.id,
        startLine: mark.startLine,
        endLine: mark.endLine,
        state: mark.state,
        textHash: mark.textHash,
        markedAt: mark.markedAt,
      }));
    files[filePath] = { marks };
  }

  return `${JSON.stringify({ version: MARKS_FILE_VERSION, files }, null, 2)}\n`;
}
