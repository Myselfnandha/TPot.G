import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  cancelPendingPrewarm,
  clearPrewarmCache,
  getPrewarmMode,
  schedulePrewarm,
  setPrewarmMode,
  setPrewarmSuspended,
} from '@/services/prewarm';

describe('prewarm service', () => {
  const fetchMock = vi.fn();

  beforeEach(() => {
    vi.useFakeTimers();
    localStorage.clear();
    sessionStorage.clear();
    setPrewarmSuspended(false);
    clearPrewarmCache();
    fetchMock.mockReset();
    fetchMock.mockResolvedValue({ ok: true });
    vi.stubGlobal('fetch', fetchMock);
    Object.defineProperty(document, 'hidden', { value: false, configurable: true });
  });

  afterEach(() => {
    clearPrewarmCache();
    setPrewarmSuspended(false);
    vi.useRealTimers();
    vi.unstubAllGlobals();
  });

  it('reads/writes prewarm mode and defaults to automatic', () => {
    expect(getPrewarmMode()).toBe('automatic');
    setPrewarmMode('performance');
    expect(getPrewarmMode()).toBe('performance');
    localStorage.setItem('tg_prewarm_mode', 'invalid');
    expect(getPrewarmMode()).toBe('automatic');
  });

  it('skips low confidence, off mode, suspended state, and hidden tab (except critical)', () => {
    schedulePrewarm(-1001, 10, 'low');
    vi.advanceTimersByTime(1000);
    expect(fetchMock).not.toHaveBeenCalled();

    setPrewarmMode('off');
    schedulePrewarm(-1001, 10, 'high');
    vi.advanceTimersByTime(1000);
    expect(fetchMock).not.toHaveBeenCalled();

    setPrewarmMode('balanced');
    setPrewarmSuspended(true);
    schedulePrewarm(-1001, 10, 'high');
    vi.advanceTimersByTime(1000);
    expect(fetchMock).not.toHaveBeenCalled();

    setPrewarmSuspended(false);
    Object.defineProperty(document, 'hidden', { value: true, configurable: true });
    schedulePrewarm(-1001, 10, 'high');
    vi.advanceTimersByTime(1000);
    expect(fetchMock).not.toHaveBeenCalled();

    schedulePrewarm(-1001, 10, 'critical');
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(fetchMock).toHaveBeenCalledWith(
      '/api/media/prewarm/-1001/10?confidence=critical',
      expect.objectContaining({ method: 'POST', credentials: 'same-origin' })
    );
  });

  it('debounces speculative calls, includes bearer token, and deduplicates succeeded TTL entries', async () => {
    localStorage.setItem('tg_power_suite_auth_token', 'tok_abc');
    setPrewarmMode('balanced');

    schedulePrewarm(-1005, 42, 'medium');
    expect(fetchMock).not.toHaveBeenCalled();

    vi.advanceTimersByTime(250);
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(fetchMock).toHaveBeenCalledWith(
      '/api/media/prewarm/-1005/42?confidence=medium',
      expect.objectContaining({
        method: 'POST',
        headers: { Authorization: 'Bearer tok_abc' },
      })
    );

    await Promise.resolve();
    await Promise.resolve();

    // Same key & confidence within TTL should be skipped
    schedulePrewarm(-1005, 42, 'medium');
    vi.advanceTimersByTime(500);
    expect(fetchMock).toHaveBeenCalledTimes(1);

    // Higher confidence escalates immediately on debounce
    schedulePrewarm(-1005, 42, 'high');
    vi.advanceTimersByTime(250);
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });

  it('does not cache failed responses so retries work', async () => {
    fetchMock.mockResolvedValueOnce({ ok: false, status: 503 });
    fetchMock.mockResolvedValueOnce({ ok: true });

    schedulePrewarm(-1007, 99, 'high', { debounceMs: 0 });
    expect(fetchMock).toHaveBeenCalledTimes(1);
    for (let i = 0; i < 6; i += 1) {
      await Promise.resolve();
    }

    schedulePrewarm(-1007, 99, 'high', { debounceMs: 0 });
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });

  it('cancels pending speculative timer and respects critical protection', () => {
    schedulePrewarm(-1001, 1, 'medium', { debounceMs: 500 });
    cancelPendingPrewarm();
    vi.advanceTimersByTime(1000);
    expect(fetchMock).not.toHaveBeenCalled();

    // Keep critical in-flight pending
    let resolveFetch!: (v: unknown) => void;
    fetchMock.mockReturnValueOnce(new Promise((r) => { resolveFetch = r; }));
    schedulePrewarm(-1001, 2, 'critical');
    expect(fetchMock).toHaveBeenCalledTimes(1);

    // Lower confidence must not cancel active critical
    schedulePrewarm(-1001, 3, 'high', { debounceMs: 0 });
    expect(fetchMock).toHaveBeenCalledTimes(1);

    resolveFetch({ ok: true });
  });
});
