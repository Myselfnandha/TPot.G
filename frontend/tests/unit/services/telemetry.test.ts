import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  MAX_CONTEXT_INFO,
  MAX_PENDING_LOGS,
  TELEMETRY_ENABLED_KEY,
  TELEMETRY_INSTALL_ID_KEY,
  buildLogsPayload,
  captureTelemetryError,
  flushTelemetryLogs,
  getOrCreateInstallId,
  getTelemetryBufferCounts,
  isTelemetryEnabled,
  recordTelemetryInfo,
  recordTelemetryLog,
  resetTelemetryBuffers,
  scrubMeta,
  scrubText,
  setTelemetryEnabled,
  type StorageLike,
} from '@/services/telemetry';

function createMemoryStorage(): StorageLike {
  const map = new Map<string, string>();
  return {
    getItem: (k) => (map.has(k) ? map.get(k)! : null),
    setItem: (k, v) => {
      map.set(k, String(v));
    },
  };
}

describe('telemetry service', () => {
  const fetchMock = vi.fn();

  beforeEach(() => {
    vi.useFakeTimers();
    localStorage.clear();
    resetTelemetryBuffers();
    setTelemetryEnabled(true);
    fetchMock.mockReset();
    fetchMock.mockResolvedValue({ ok: true });
    vi.stubGlobal('fetch', fetchMock);
  });

  afterEach(() => {
    resetTelemetryBuffers();
    vi.useRealTimers();
    vi.unstubAllGlobals();
  });

  it('scrubs secrets, tokens, stream URLs, query strings, emails, phones, ids, and paths', () => {
    const raw = [
      'bot=123456789:ABCDEFGHIJKLMNOPQRSTUVWXYZabcdef1234',
      'jwt=eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U',
      'Bearer my_secret_token_value',
      'https://user:pass@example.com/api?token=secret123',
      'https://host.local/api/stream/123/456/file.mp4?sig=abc',
      'chat_id=-1001234567890',
      'user@example.com',
      'phone=+1 555-123-4567',
      'C:\\Users\\Alice\\secret.mp4',
      '/home/alice/videos/movie.mkv',
    ].join(' ');

    const scrubbed = scrubText(raw);
    expect(scrubbed).toContain('[REDACTED_BOT_TOKEN]');
    expect(scrubbed).toContain('[REDACTED_JWT]');
    expect(scrubbed).toContain('Bearer [REDACTED]');
    expect(scrubbed).toContain('[REDACTED_STREAM_URL]');
    expect(scrubbed).toContain('[REDACTED_ID]');
    expect(scrubbed).toContain('[REDACTED_EMAIL]');
    expect(scrubbed).toContain('[REDACTED_PHONE]');
    expect(scrubbed).toContain('[REDACTED_PATH]');
    expect(scrubbed).not.toContain('pass@');
    expect(scrubbed).not.toContain('user@example.com');
    expect(scrubbed).not.toContain('secret123');
    expect(scrubText('a'.repeat(50), 10)).toHaveLength(10);
  });

  it('scrubMeta drops blocked keys, keeps safe primitives, and scrubs string values', () => {
    const cleaned = scrubMeta({
      token: 'secret',
      chat_id: -100123,
      component_state: 'ready',
      retry_count: 3,
      ok: true,
      note: 'contact a@b.com',
      bad_num: Number.NaN,
      nested: { skip: true },
    });

    expect(cleaned).toEqual({
      component_state: 'ready',
      retry_count: 3,
      ok: true,
      note: 'contact [REDACTED_EMAIL]',
    });
    expect(scrubMeta(null)).toBeUndefined();
    expect(scrubMeta({ password: 'x', api_key: 'y' })).toBeUndefined();
  });

  it('manages enabled flag and persistent install id with StorageLike', () => {
    const store = createMemoryStorage();
    expect(isTelemetryEnabled(store)).toBe(true);
    setTelemetryEnabled(false, store);
    expect(store.getItem(TELEMETRY_ENABLED_KEY)).toBe('false');
    expect(isTelemetryEnabled(store)).toBe(false);

    const id1 = getOrCreateInstallId(store);
    const id2 = getOrCreateInstallId(store);
    expect(id1.length).toBeGreaterThan(8);
    expect(id2).toBe(id1);
    expect(store.getItem(TELEMETRY_INSTALL_ID_KEY)).toBe(id1);
  });

  it('bounds contextInfo and pendingLogs buffers and builds payload safely', () => {
    for (let i = 0; i < MAX_CONTEXT_INFO + 10; i += 1) {
      recordTelemetryInfo('ui', `ctx ${i}`);
    }
    for (let i = 0; i < MAX_PENDING_LOGS + 10; i += 1) {
      recordTelemetryLog({ level: 'error', component: 'api', message: `err ${i}` });
    }

    expect(getTelemetryBufferCounts()).toEqual({
      contextInfo: MAX_CONTEXT_INFO,
      pendingLogs: MAX_PENDING_LOGS,
    });

    const payload = buildLogsPayload({
      installId: 'install-1',
      appVersion: '19.0.0',
      logs: [{ ts_ms: 1000, level: 'warn', component: 'player', message: 'msg', meta: { token: 'x', ok: true } }],
      contextInfo: [{ ts_ms: 900, component: 'router', message: 'navigated' }],
    });

    expect(payload.platform).toBe('frontend');
    expect(payload.install_id).toBe('install-1');
    expect(payload.app_version).toBe('19.0.0');
    expect(payload.logs[0].meta).toEqual({ ok: true });
    expect(payload.context_info).toHaveLength(1);
  });

  it('flushes errors on debounce, flushes crash with sendBeacon, and drops buffers when disabled', async () => {
    const sendBeacon = vi.fn().mockReturnValue(true);
    Object.defineProperty(navigator, 'sendBeacon', { value: sendBeacon, configurable: true });

    captureTelemetryError('player', new TypeError('decode failed'), {
      meta: { code: 'E_DEC', authorization: 'Bearer secret' },
    });
    expect(fetchMock).not.toHaveBeenCalled();

    await vi.advanceTimersByTimeAsync(2500);
    expect(fetchMock).toHaveBeenCalledTimes(1);
    const [, init] = fetchMock.mock.calls[0];
    const parsed = JSON.parse(init.body);
    expect(parsed.logs[0].component).toBe('player');
    expect(parsed.logs[0].error_code).toBe('TypeError');
    expect(parsed.logs[0].meta).toEqual({ code: 'E_DEC' });

    recordTelemetryLog({ level: 'crash', component: 'app', message: 'fatal' });
    expect(sendBeacon).toHaveBeenCalledTimes(1);

    setTelemetryEnabled(false);
    recordTelemetryLog({ level: 'error', component: 'app', message: 'ignored' });
    expect(getTelemetryBufferCounts()).toEqual({ contextInfo: 0, pendingLogs: 0 });
    expect(await flushTelemetryLogs()).toBe(false);
  });
});
