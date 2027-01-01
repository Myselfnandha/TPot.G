import { describe, expect, it, vi, beforeEach, afterEach } from 'vitest';
import {
  readJsonStorage,
  readStorage,
  safeCopyToClipboard,
  writeJsonStorage,
  writeStorage,
} from '@/lib/clipboard';

describe('clipboard & storage helpers', () => {
  beforeEach(() => {
    localStorage.clear();
    sessionStorage.clear();
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('safeCopyToClipboard returns false for empty string', async () => {
    expect(await safeCopyToClipboard('')).toBe(false);
  });

  it('safeCopyToClipboard uses navigator.clipboard.writeText when available', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: { writeText },
    });

    expect(await safeCopyToClipboard('hello')).toBe(true);
    expect(writeText).toHaveBeenCalledWith('hello');
  });

  it('safeCopyToClipboard falls back to execCommand when clipboard API rejects', async () => {
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: { writeText: vi.fn().mockRejectedValue(new Error('blocked')) },
    });
    const execMock = vi.fn().mockReturnValue(true);
    document.execCommand = execMock;

    expect(await safeCopyToClipboard('fallback text')).toBe(true);
    expect(execMock).toHaveBeenCalledWith('copy');
  });

  it('readStorage and writeStorage persist and return fallback', () => {
    expect(readStorage('missing', 'def')).toBe('def');
    writeStorage('k', 'val');
    expect(readStorage('k', 'def')).toBe('val');
  });

  it('readJsonStorage and writeJsonStorage handle local and session storage', () => {
    writeJsonStorage('obj', { a: 1 }, 'local');
    expect(readJsonStorage('obj', { a: 0 }, 'local')).toEqual({ a: 1 });

    writeJsonStorage('sobj', [1, 2], 'session');
    expect(readJsonStorage('sobj', [], 'session')).toEqual([1, 2]);

    localStorage.setItem('bad', '{not-json');
    expect(readJsonStorage('bad', { ok: false }, 'local')).toEqual({ ok: false });
  });
});
