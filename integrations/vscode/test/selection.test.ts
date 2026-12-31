import { describe, expect, it } from 'vitest';
import { selectionToLineRange } from '../src/core/selection';

describe('selectionToLineRange', () => {
  it('returns undefined for an empty selection', () => {
    expect(selectionToLineRange({ start: { line: 3, character: 5 }, end: { line: 3, character: 5 } })).toBeUndefined();
  });

  it('maps a within-line selection to that single line', () => {
    expect(selectionToLineRange({ start: { line: 3, character: 2 }, end: { line: 3, character: 8 } })).toEqual({
      startLine: 3,
      endLine: 3,
    });
  });

  it('includes the final line when the selection ends mid-line', () => {
    expect(selectionToLineRange({ start: { line: 2, character: 4 }, end: { line: 7, character: 3 } })).toEqual({
      startLine: 2,
      endLine: 7,
    });
  });

  it('excludes a trailing line when the selection ends at column 0', () => {
    expect(selectionToLineRange({ start: { line: 2, character: 4 }, end: { line: 7, character: 0 } })).toEqual({
      startLine: 2,
      endLine: 6,
    });
  });

  it('keeps a full-line selection that starts and ends at column 0', () => {
    expect(selectionToLineRange({ start: { line: 5, character: 0 }, end: { line: 8, character: 0 } })).toEqual({
      startLine: 5,
      endLine: 7,
    });
  });

  it('normalizes reversed positions', () => {
    expect(selectionToLineRange({ start: { line: 6, character: 2 }, end: { line: 2, character: 1 } })).toEqual({
      startLine: 2,
      endLine: 6,
    });
  });
});
