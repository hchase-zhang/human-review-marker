import { describe, expect, it } from 'vitest';
import {
  isMarksStoragePath,
  isPathAtOrUnder,
  mapRelativePathUnderRename,
  shouldPruneStaleMarks,
} from '../src/core/source-cleanup';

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

describe('isPathAtOrUnder', () => {
  it('matches the path itself and nested paths', () => {
    expect(isPathAtOrUnder('src/deleted.ts', 'src/deleted.ts')).toBe(true);
    expect(isPathAtOrUnder('src/deleted.ts/index.ts', 'src/deleted.ts')).toBe(true);
    expect(isPathAtOrUnder('src/dir/nested/file.ts', 'src/dir')).toBe(true);
  });

  it('does not match sibling paths that share a prefix', () => {
    expect(isPathAtOrUnder('src/deleted.ts.bak', 'src/deleted.ts')).toBe(false);
    expect(isPathAtOrUnder('src/dir2/file.ts', 'src/dir')).toBe(false);
    expect(isPathAtOrUnder('src/file.ts', 'src/dir')).toBe(false);
  });
});

describe('mapRelativePathUnderRename', () => {
  it('maps an exact file rename', () => {
    expect(mapRelativePathUnderRename('src/a.ts', 'src/a.ts', 'src/b.ts')).toBe('src/b.ts');
  });

  it('maps files nested under a renamed directory', () => {
    expect(mapRelativePathUnderRename('src/a.ts', 'src', 'src-new')).toBe('src-new/a.ts');
    expect(mapRelativePathUnderRename('src/nested/b.ts', 'src', 'dest/lib')).toBe(
      'dest/lib/nested/b.ts',
    );
  });

  it('does not match sibling paths that share a prefix', () => {
    expect(mapRelativePathUnderRename('dir2/a.ts', 'dir', 'renamed')).toBeUndefined();
    expect(mapRelativePathUnderRename('dir.bak/a.ts', 'dir', 'renamed')).toBeUndefined();
    expect(mapRelativePathUnderRename('other/a.ts', 'dir', 'renamed')).toBeUndefined();
  });

  it('matches paths case-sensitively', () => {
    expect(mapRelativePathUnderRename('Dir/a.ts', 'dir', 'renamed')).toBeUndefined();
    expect(mapRelativePathUnderRename('Dir/a.ts', 'Dir', 'renamed')).toBe('renamed/a.ts');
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
