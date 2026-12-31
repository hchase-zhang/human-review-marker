import { describe, expect, it } from 'vitest';
import { hashMarkedLines, sha256Prefixed } from '../src/core/hash';

describe('hashMarkedLines', () => {
  it('hashes the selected lines joined by newlines without a trailing newline', () => {
    const lines = ['alpha', 'beta', 'gamma'];
    expect(hashMarkedLines(lines, 1, 2)).toBe(sha256Prefixed('beta\ngamma'));
  });

  it('hashes a single line', () => {
    const lines = ['alpha', 'beta'];
    expect(hashMarkedLines(lines, 1, 1)).toBe(sha256Prefixed('beta'));
  });

  it('hashes an empty line as the empty string', () => {
    expect(hashMarkedLines([''], 0, 0)).toBe('sha256:e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855');
  });

  it('hashes UTF-8 content consistently', () => {
    const lines = ['人工审阅', '🙂 review'];
    expect(hashMarkedLines(lines, 0, 1)).toBe(sha256Prefixed('人工审阅\n🙂 review'));
  });

  it('changes when line content changes', () => {
    expect(hashMarkedLines(['const a = 1;'], 0, 0)).not.toBe(hashMarkedLines(['const a = 2;'], 0, 0));
  });
});
