import { createHash } from 'node:crypto';

export function sha256Prefixed(text: string): string {
  return `sha256:${createHash('sha256').update(text, 'utf8').digest('hex')}`;
}

/**
 * Hash the text of lines [startLine, endLine] (inclusive), joined with "\n".
 */
export function hashMarkedLines(lines: readonly string[], startLine: number, endLine: number): string {
  return sha256Prefixed(lines.slice(startLine, endLine + 1).join('\n'));
}
