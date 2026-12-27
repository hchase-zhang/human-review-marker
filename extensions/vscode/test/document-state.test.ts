import { describe, expect, it } from 'vitest';
import {
  normalizeTextForComparison,
  resolveDocumentState,
  splitSourceTextLines,
} from '../src/core/document-state';

describe('resolveDocumentState', () => {
  it('is clean when the document is not dirty and both texts match', () => {
    expect(resolveDocumentState(false, 'const a = 1;\nconst b = 2;\n', 'const a = 1;\nconst b = 2;\n')).toBe(
      'clean',
    );
  });

  it('is dirty when the document has unsaved changes even if text matches', () => {
    expect(resolveDocumentState(true, 'same', 'same')).toBe('dirty');
  });

  it('is dirty when the buffer differs from the source file', () => {
    expect(resolveDocumentState(false, 'const a = 1;\n', 'const a = 2;\n')).toBe('dirty');
  });

  it('ignores a leading byte order mark on either side', () => {
    expect(resolveDocumentState(false, '\uFEFFconst a = 1;\n', 'const a = 1;\n')).toBe('clean');
    expect(resolveDocumentState(false, 'const a = 1;\n', '\uFEFFconst a = 1;\n')).toBe('clean');
  });

  it('treats CRLF and CR line endings as equivalent to LF', () => {
    expect(resolveDocumentState(false, 'a\r\nb\r\n', 'a\nb\n')).toBe('clean');
    expect(resolveDocumentState(false, 'a\rb\r', 'a\nb\n')).toBe('clean');
  });

  it('does not ignore content differences after normalization', () => {
    expect(resolveDocumentState(false, '\uFEFFa\r\nb', 'a\nb\n')).toBe('dirty');
  });
});

describe('normalizeTextForComparison', () => {
  it('strips only a leading byte order mark', () => {
    expect(normalizeTextForComparison('\uFEFFa\r\nb\rc\uFEFF')).toBe('a\nb\nc\uFEFF');
  });
});

describe('splitSourceTextLines', () => {
  it('splits normalized source text into editor-style lines', () => {
    expect(splitSourceTextLines('\uFEFFa\r\nb\rc\n')).toEqual(['a', 'b', 'c', '']);
    expect(splitSourceTextLines('single')).toEqual(['single']);
    expect(splitSourceTextLines('')).toEqual(['']);
  });
});
