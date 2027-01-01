import { act, renderHook } from '@testing-library/react';
import { describe, expect, it, vi, beforeEach, afterEach } from 'vitest';
import { useQrCountdown } from '@/hooks/useQrCountdown';

describe('useQrCountdown', () => {
  beforeEach(() => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date('2026-12-31T12:00:00Z'));
  });

  afterEach(() => {
    vi.useRealTimers();
  });

  it('counts down from expiresIn and fires onExpire after grace buffer', () => {
    const onExpire = vi.fn();
    const { result } = renderHook(() =>
      useQrCountdown({ active: true, expiresIn: 10, onExpire }),
    );

    expect(result.current.remainingSecs).toBe(10);
    expect(result.current.progressPct).toBe(100);

    act(() => {
      vi.advanceTimersByTime(5000);
    });
    expect(result.current.remainingSecs).toBe(5);
    expect(result.current.progressPct).toBe(50);
    expect(onExpire).not.toHaveBeenCalled();

    act(() => {
      vi.advanceTimersByTime(7000);
    });
    expect(result.current.remainingSecs).toBe(0);
    expect(onExpire).toHaveBeenCalledTimes(1);
  });

  it('stays at zero when inactive', () => {
    const { result } = renderHook(() =>
      useQrCountdown({ active: false, expiresIn: 30 }),
    );
    expect(result.current.remainingSecs).toBe(0);
    expect(result.current.progressPct).toBe(0);
  });
});
