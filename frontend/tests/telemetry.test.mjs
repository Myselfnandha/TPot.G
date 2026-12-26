import assert from 'node:assert/strict';
import { describe, it, beforeEach } from 'node:test';
import {
  MAX_CONTEXT_INFO,
  MAX_PENDING_LOGS,
  TELEMETRY_ENABLED_KEY,
  TELEMETRY_INSTALL_ID_KEY,
  buildLogsPayload,
  getOrCreateInstallId,
  getTelemetryBufferCounts,
  isTelemetryEnabled,
  recordTelemetryInfo,
  recordTelemetryLog,
  resetTelemetryBuffers,
  scrubMeta,
  scrubText,
  setTelemetryEnabled,
} from '../src/services/telemetry.ts';

function createMemoryStorage(initial = {}) {
  const map = new Map(Object.entries(initial));
  return {
    getItem: (key) => (map.has(key) ? map.get(key) : null),
    setItem: (key, value) => {
      map.set(key, String(value));
    },
    dump: () => Object.fromEntries(map.entries()),
  };
}

describe('frontend anonymous telemetry', () => {
  beforeEach(() => {
    resetTelemetryBuffers();
  });

  it('scrubs bot tokens, Bearer headers, and JWTs', () => {
    const fakeJwt = ['eyJhbGciOiJIUzI1NiJ9', 'eyJzdWIiOiIxMjM0NTY3ODkwIn0', 'signature123456789'].join('.');
    const raw =
      `Bot 123456789:ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghi failed with Bearer abc123.def_456 and ${fakeJwt}`;
    const clean = scrubText(raw);
    assert.ok(!clean.includes('123456789:ABCDEFGHIJKLMNOPQRSTUVWXYZ'));
    assert.ok(!clean.includes('abc123.def_456'));
    assert.ok(!clean.includes('eyJhbGciOiJIUzI1NiJ9'));
    assert.match(clean, /\[REDACTED_BOT_TOKEN\]/);
    assert.match(clean, /Bearer \[REDACTED\]/);
    assert.match(clean, /\[REDACTED_JWT\]/);
  });

  it('scrubs emails, phone numbers, chat/user IDs, stream URLs, query strings, and absolute paths', () => {
    const raw = [
      'email=alice.smith@example.com',
      'phone=+1 (415) 555-2671',
      'chat_id=-1001234567890 user_id=987654321',
      'url=https://example.com/watch?token=supersecret&sig=abc',
      'stream=http://127.0.0.1:8000/api/stream/12345?hash=xyz',
      'posix=/home/alice/videos/movie.mkv',
      'win=C:\\Users\\Alice\\Videos\\secret.mp4',
    ].join(' ');
    const clean = scrubText(raw);

    assert.ok(!clean.includes('alice.smith@example.com'));
    assert.ok(!clean.includes('555-2671'));
    assert.ok(!clean.includes('-1001234567890'));
    assert.ok(!clean.includes('987654321'));
    assert.ok(!clean.includes('supersecret'));
    assert.ok(!clean.includes('hash=xyz'));
    assert.ok(!clean.includes('/home/alice/videos'));
    assert.ok(!clean.includes('C:\\Users\\Alice'));

    assert.match(clean, /\[REDACTED_EMAIL\]/);
    assert.match(clean, /\[REDACTED_PHONE\]/);
    assert.match(clean, /\[REDACTED_ID\]/);
    assert.match(clean, /\[REDACTED_STREAM_URL\]/);
    assert.match(clean, /\[REDACTED_PATH\]/);
  });

  it('scrubs blocked meta keys and sanitizes allowed string values', () => {
    const meta = scrubMeta({
      token: 'secret',
      chat_id: 12345,
      filename: 'private.mkv',
      lineno: 42,
      retryable: true,
      note: 'path /home/bob/file.ts failed',
    });
    assert.deepEqual(meta, {
      lineno: 42,
      retryable: true,
      note: 'path [REDACTED_PATH] failed',
    });
  });

  it('defaults telemetry enabled to true and persists opt-out toggle', () => {
    const storage = createMemoryStorage();
    assert.equal(isTelemetryEnabled(storage), true);

    setTelemetryEnabled(false, storage);
    assert.equal(storage.getItem(TELEMETRY_ENABLED_KEY), 'false');
    assert.equal(isTelemetryEnabled(storage), false);

    setTelemetryEnabled(true, storage);
    assert.equal(storage.getItem(TELEMETRY_ENABLED_KEY), 'true');
    assert.equal(isTelemetryEnabled(storage), true);
  });

  it('creates and persists a random install_id', () => {
    const storage = createMemoryStorage();
    const first = getOrCreateInstallId(storage);
    const second = getOrCreateInstallId(storage);
    assert.equal(first, second);
    assert.equal(storage.getItem(TELEMETRY_INSTALL_ID_KEY), first);
    assert.match(first, /^[0-9a-f-]{36}$/i);
  });

  it('enforces bounded ring buffers for INFO context and pending logs', () => {
    for (let i = 0; i < MAX_CONTEXT_INFO + 15; i += 1) {
      recordTelemetryInfo('ui', `info line ${i}`);
    }
    for (let i = 0; i < MAX_PENDING_LOGS + 20; i += 1) {
      recordTelemetryLog({
        level: 'error',
        component: 'player',
        message: `error line ${i}`,
      });
    }
    const counts = getTelemetryBufferCounts();
    assert.equal(counts.contextInfo, MAX_CONTEXT_INFO);
    assert.equal(counts.pendingLogs, MAX_PENDING_LOGS);
  });

  it('builds a schema-compliant payload and scrubs entries', () => {
    const logs = Array.from({ length: MAX_PENDING_LOGS + 5 }, (_, i) => ({
      ts_ms: 1700000000000 + i,
      level: 'error',
      component: 'app',
      error_code: 'TypeError',
      message: `err ${i} chat_id=9999999`,
      stack: 'at fn (/home/user/src/app.ts:10:2)',
      meta: { token: 'drop-me', attempt: i },
    }));
    const contextInfo = Array.from({ length: MAX_CONTEXT_INFO + 5 }, (_, i) => ({
      ts_ms: 1700000000000 + i,
      component: 'router',
      message: `nav ${i} alice@example.com`,
    }));

    const payload = buildLogsPayload({
      installId: 'test-install-id',
      appVersion: '17.0.0',
      logs,
      contextInfo,
    });

    assert.equal(payload.install_id, 'test-install-id');
    assert.equal(payload.platform, 'frontend');
    assert.equal(payload.app_version, '17.0.0');
    assert.equal(payload.logs.length, MAX_PENDING_LOGS);
    assert.equal(payload.context_info.length, MAX_CONTEXT_INFO);

    const lastLog = payload.logs.at(-1);
    assert.equal(lastLog.level, 'error');
    assert.ok(!lastLog.message.includes('9999999'));
    assert.ok(!lastLog.stack.includes('/home/user'));
    assert.equal('token' in lastLog.meta, false);
    assert.equal(lastLog.meta.attempt, MAX_PENDING_LOGS + 4);

    const lastInfo = payload.context_info.at(-1);
    assert.ok(!lastInfo.message.includes('alice@example.com'));
  });
});
