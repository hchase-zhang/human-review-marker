import { describe, expect, it } from 'vitest';
import { isMarksStoragePath, shouldPruneStaleMarks } from '../src/core/source-cleanup';

describe('isMarksStoragePath', () => {
  it('matches the marks directory and files inside it', () => {
    expect(isMarksStoragePath('.human-review-marker')).toBe(true);
    expect(isMarksStoragePath('.human-review-marker/marks.json')).toBe(true);
    expect(isMarksStoragePath('.human-review-marker/nested/file.json')).toBe(true);
  });

  it('does not match other workspace paths', () => {
    expect(isMarksStoragePath('src/sample.ts')).toBe(false);
    expect(isMarksStoragePath('human-review-marker.ts')).toBe(false);
    expect(isMarksStoragePath('.human-review-marker-notes/file.md')).toBe(false);
  });
});

describe('shouldPruneStaleMarks', () => {
  it('prunes an unopened source file that has marks', () => {
    expect(
      shouldPruneStaleMarks({
        relativePath: 'src/sample.ts',
        hasMarks: true,
      }),
    ).toBe(true);
  });

  it('skips files without marks', () => {
    expect(
      shouldPruneStaleMarks({
        relativePath: 'src/sample.ts',
        hasMarks: false,
      }),
    ).toBe(false);
  });

  it('skips marks storage files', () => {
    expect(
      shouldPruneStaleMarks({
        relativePath: '.human-review-marker/marks.json',
        hasMarks: true,
      }),
    ).toBe(false);
  });

  it('freezes pruning for an open dirty document', () => {
    expect(
      shouldPruneStaleMarks({
        relativePath: 'src/sample.ts',
        hasMarks: true,
        document: { isDirty: true, bufferText: 'same', sourceText: 'same' },
      }),
    ).toBe(false);
  });

  it('freezes pruning while the open buffer differs from the source file', () => {
    expect(
      shouldPruneStaleMarks({
        relativePath: 'src/sample.ts',
        hasMarks: true,
        document: { isDirty: false, bufferText: 'old buffer', sourceText: 'new source' },
      }),
    ).toBe(false);
  });

  it('prunes an open clean document whose buffer matches the source file', () => {
    expect(
      shouldPruneStaleMarks({
        relativePath: 'src/sample.ts',
        hasMarks: true,
        document: { isDirty: false, bufferText: '\uFEFFsame\r\n', sourceText: 'same\n' },
      }),
    ).toBe(true);
  });
});
