import assert from 'node:assert/strict';
import test from 'node:test';

// Minimal browser globals stub for testing prewarm.ts in Node.
const storage = new Map();
globalThis.window = {
  localStorage: {
    getItem: (k) => storage.get(k) ?? null,
    setItem: (k, v) => storage.set(k, String(v)),
  },
  sessionStorage: { getItem: (k) => storage.get(k) ?? null },
};
globalThis.document = { hidden: false };

const {
  schedulePrewarm,
  cancelPendingPrewarm,
  clearPrewarmCache,
  getPrewarmMode,
  setPrewarmMode,
  setPrewarmSuspended,
} = await import('../src/services/prewarm.ts');

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

test('low confidence never sends a network request', async () => {
  clearPrewarmCache();
  const calls = [];
  globalThis.fetch = async (url, init) => {
    calls.push({ url, init });
    return { ok: true, status: 200 };
  };
  schedulePrewarm('-100123', 1, 'low', { debounceMs: 0 });
  await sleep(30);
  assert.equal(calls.length, 0);
});

test('critical bypasses debounce and sends ?confidence=critical', async () => {
  clearPrewarmCache();
  const calls = [];
  globalThis.fetch = async (url, init) => {
    calls.push({ url, init });
    return { ok: true, status: 200 };
  };
  schedulePrewarm('-100123', 2, 'critical', { debounceMs: 500 });
  assert.equal(calls.length, 1);
  assert.match(calls[0].url, /\?confidence=critical$/);
  assert.equal(calls[0].init.method, 'POST');
});

test('failed prewarm is never cached so retries succeed', async () => {
  clearPrewarmCache();
  let attempt = 0;
  globalThis.fetch = async () => {
    attempt += 1;
    if (attempt === 1) return { ok: false, status: 503 };
    return { ok: true, status: 200 };
  };
  schedulePrewarm('-100123', 3, 'medium', { debounceMs: 0, ttlMs: 30_000 });
  await sleep(20);
  assert.equal(attempt, 1);

  // Retry after 503 MUST fire (not suppressed by TTL cache).
  schedulePrewarm('-100123', 3, 'medium', { debounceMs: 0, ttlMs: 30_000 });
  await sleep(20);
  assert.equal(attempt, 2);

  // Now that attempt 2 succeeded, duplicate medium within TTL IS suppressed.
  schedulePrewarm('-100123', 3, 'medium', { debounceMs: 0, ttlMs: 30_000 });
  await sleep(20);
  assert.equal(attempt, 2);

  // Escalation from medium -> high within TTL IS allowed.
  schedulePrewarm('-100123', 3, 'high', { debounceMs: 0, ttlMs: 30_000 });
  await sleep(20);
  assert.equal(attempt, 3);
});

test('speculative cancelPendingPrewarm does not abort active critical request', async () => {
  clearPrewarmCache();
  let aborted = false;
  let resolveFetch;
  globalThis.fetch = (_url, init) =>
    new Promise((resolve) => {
      resolveFetch = resolve;
      init.signal.addEventListener('abort', () => {
        aborted = true;
      });
    });

  schedulePrewarm('-100123', 4, 'critical');
  cancelPendingPrewarm();
  assert.equal(aborted, false);

  schedulePrewarm('-100123', 5, 'medium', { debounceMs: 0 });
  assert.equal(aborted, false);

  cancelPendingPrewarm({ includeCritical: true });
  assert.equal(aborted, true);
  if (resolveFetch) resolveFetch({ ok: true, status: 200 });
});

test('rapid scrolling cancels previous speculative timer (latest-selection-wins)', async () => {
  clearPrewarmCache();
  const urls = [];
  globalThis.fetch = async (url) => {
    urls.push(url);
    return { ok: true, status: 200 };
  };

  schedulePrewarm('-100123', 10, 'medium', { debounceMs: 40 });
  schedulePrewarm('-100123', 11, 'medium', { debounceMs: 40 });
  schedulePrewarm('-100123', 12, 'medium', { debounceMs: 40 });
  await sleep(100);
  assert.equal(urls.length, 1);
  assert.match(urls[0], /\/12\?confidence=medium$/);
});

test('user mode off, conservative downgrade, and buffering suspension work', async () => {
  clearPrewarmCache();
  const urls = [];
  globalThis.fetch = async (url) => {
    urls.push(url);
    return { ok: true, status: 200 };
  };

  assert.equal(getPrewarmMode(), 'automatic');
  setPrewarmMode('off');
  schedulePrewarm('-100123', 20, 'medium', { debounceMs: 0 });
  await sleep(20);
  assert.equal(urls.length, 0);

  // Critical still bypasses mode=off for explicit playback.
  schedulePrewarm('-100123', 20, 'critical');
  assert.equal(urls.length, 1);
  assert.match(urls[0], /\?confidence=critical$/);
  await sleep(10);

  setPrewarmMode('conservative');
  schedulePrewarm('-100123', 21, 'high', { debounceMs: 0 });
  await sleep(20);
  assert.equal(urls.length, 2);
  assert.match(urls[1], /\?confidence=medium$/);

  setPrewarmMode('automatic');
  setPrewarmSuspended(true);
  schedulePrewarm('-100123', 22, 'medium', { debounceMs: 0 });
  await sleep(20);
  assert.equal(urls.length, 2);
  setPrewarmSuspended(false);
});
