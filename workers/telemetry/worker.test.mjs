import test from "node:test";
import assert from "node:assert/strict";
import worker from "./worker.js";

function createMockDb({ shouldThrow = false } = {}) {
  // mimic the chained d1 prepare().bind().run()/.all() api in memory
  const statements = [];
  const rows = []; // telemetry_events rows (kept for backward-compat assertions)
  const logSamples = [];
  const errorGroups = new Map();
  let nextLogId = 1;

  const db = {
    statements,
    rows,
    logSamples,
    errorGroups,
    prepare(sql) {
      return {
        bind(...params) {
          return {
            async run() {
              if (shouldThrow) {
                throw new Error("D1 failure");
              }
              statements.push({ sql, params });

              if (/INSERT INTO telemetry_events/i.test(sql)) {
                rows.push({
                  install_id: params[0],
                  event: params[1],
                  app_version: params[2],
                  flavor: params[3],
                  player: params[4],
                  duration_ms: params[5],
                  error_code: params[6],
                  meta: params[7],
                });
                return { success: true, meta: { changes: 1 } };
              }

              if (/INSERT INTO log_samples/i.test(sql)) {
                logSamples.push({
                  id: nextLogId++,
                  fingerprint: params[0],
                  install_id: params[1],
                  platform: params[2],
                  app_version: params[3],
                  flavor: params[4],
                  level: params[5],
                  component: params[6],
                  error_code: params[7],
                  message: params[8],
                  stack: params[9],
                  context_info: params[10],
                  meta: params[11],
                  created_at: params[12],
                });
                return { success: true, meta: { changes: 1 } };
              }

              if (/INSERT INTO error_groups/i.test(sql)) {
                const [
                  fingerprint,
                  platform,
                  component,
                  errorCode,
                  level,
                  sampleMessage,
                  sampleStack,
                  firstSeenAt,
                  lastSeenAt,
                  appVersion,
                ] = params;

                const existing = errorGroups.get(fingerprint);
                if (!existing) {
                  errorGroups.set(fingerprint, {
                    fingerprint,
                    platform,
                    component,
                    error_code: errorCode,
                    level,
                    sample_message: sampleMessage,
                    sample_stack: sampleStack,
                    occurrences: 1,
                    status: "pending",
                    pr_url: null,
                    pr_note: null,
                    first_seen_at: firstSeenAt,
                    last_seen_at: lastSeenAt,
                    app_version: appVersion,
                  });
                } else {
                  const shouldReopen =
                    existing.status === "merged" &&
                    appVersion !== null &&
                    (existing.app_version === null ||
                      existing.app_version !== appVersion);
                  existing.occurrences += 1;
                  existing.last_seen_at = lastSeenAt;
                  existing.level = level;
                  existing.sample_message =
                    sampleMessage ?? existing.sample_message;
                  existing.sample_stack = sampleStack ?? existing.sample_stack;
                  existing.status = shouldReopen ? "pending" : existing.status;
                  existing.app_version = appVersion ?? existing.app_version;
                }
                return { success: true, meta: { changes: 1 } };
              }

              if (/UPDATE error_groups/i.test(sql)) {
                const [status, prUrl, prNote, fingerprint] = params;
                const existing = errorGroups.get(fingerprint);
                if (!existing) {
                  return { success: true, meta: { changes: 0 } };
                }
                existing.status = status;
                existing.pr_url = prUrl;
                existing.pr_note = prNote;
                return { success: true, meta: { changes: 1 } };
              }

              return { success: true, meta: { changes: 0 } };
            },

            async all() {
              if (shouldThrow) {
                throw new Error("D1 failure");
              }
              statements.push({ sql, params });

              if (/FROM error_groups/i.test(sql)) {
                const [status, limit] = params;
                const results = Array.from(errorGroups.values())
                  .filter((g) => g.status === status)
                  .sort((a, b) =>
                    String(b.last_seen_at).localeCompare(String(a.last_seen_at))
                  )
                  .slice(0, limit)
                  .map((g) => ({ ...g }));
                return { results };
              }

              if (/FROM log_samples/i.test(sql)) {
                const [fingerprint, limit] = params;
                const results = logSamples
                  .filter((s) => s.fingerprint === fingerprint)
                  .sort((a, b) => {
                    const cmp = String(b.created_at).localeCompare(
                      String(a.created_at)
                    );
                    return cmp !== 0 ? cmp : b.id - a.id;
                  })
                  .slice(0, limit)
                  .map((s) => ({ ...s }));
                return { results };
              }

              return { results: [] };
            },
          };
        },
      };
    },
  };

  return db;
}

function makeRequest(path, { method = "GET", body, headers = {} } = {}) {
  const init = { method, headers: { ...headers } };
  if (body !== undefined) {
    init.body = typeof body === "string" ? body : JSON.stringify(body);
    if (!init.headers["Content-Type"]) {
      init.headers["Content-Type"] = "application/json";
    }
  }
  return new Request(`https://telemetry.example.com${path}`, init);
}

test("OPTIONS returns 204 with CORS headers", async () => {
  const db = createMockDb();
  const res = await worker.fetch(makeRequest("/v1/events", { method: "OPTIONS" }), {
    DB: db,
  });

  assert.equal(res.status, 204);
  assert.equal(res.headers.get("Access-Control-Allow-Origin"), "*");
  assert.equal(
    res.headers.get("Access-Control-Allow-Methods"),
    "GET, POST, OPTIONS"
  );
  assert.equal(res.headers.get("Access-Control-Allow-Headers"), "Content-Type");
  assert.equal(await res.text(), "");
});

test("GET /v1/health returns 200 service status with CORS headers", async () => {
  const db = createMockDb();
  const res = await worker.fetch(makeRequest("/v1/health"), { DB: db });

  assert.equal(res.status, 200);
  assert.equal(res.headers.get("Content-Type"), "application/json");
  assert.equal(res.headers.get("Access-Control-Allow-Origin"), "*");
  assert.deepEqual(await res.json(), {
    ok: true,
    service: "tpotg-telemetry",
  });
});

test("POST /v1/events validates, clamps fields, inserts into D1, and returns 202", async () => {
  const db = createMockDb();
  const res = await worker.fetch(
    makeRequest("/v1/events", {
      method: "POST",
      body: {
        install_id: `  ${"a".repeat(80)}  `,
        event: `  ${"e".repeat(150)}  `,
        app_version: "v".repeat(80),
        flavor: "f".repeat(40),
        player: "p".repeat(80),
        duration_ms: 1234.6,
        error_code: "c".repeat(160),
        meta: { codec: "hevc", retries: 2 },
      },
    }),
    { DB: db }
  );

  assert.equal(res.status, 202);
  assert.equal(res.headers.get("Access-Control-Allow-Origin"), "*");
  assert.deepEqual(await res.json(), { ok: true });

  assert.equal(db.rows.length, 1);
  assert.match(db.statements[0].sql, /INSERT INTO telemetry_events/i);
  assert.deepEqual(db.rows[0], {
    install_id: "a".repeat(64),
    event: "e".repeat(128),
    app_version: "v".repeat(64),
    flavor: "f".repeat(32),
    player: "p".repeat(64),
    duration_ms: 1235,
    error_code: "c".repeat(128),
    meta: JSON.stringify({ codec: "hevc", retries: 2 }),
  });
});

test("POST /v1/events normalizes invalid optional fields and oversized meta to null", async () => {
  const db = createMockDb();
  const res = await worker.fetch(
    makeRequest("/v1/events", {
      method: "POST",
      body: {
        install_id: "install-1",
        event: "playback_start",
        app_version: "   ",
        flavor: 123,
        player: "",
        duration_ms: Number.POSITIVE_INFINITY,
        error_code: null,
        meta: { blob: "x".repeat(4100) },
      },
    }),
    { DB: db }
  );

  assert.equal(res.status, 202);
  assert.deepEqual(await res.json(), { ok: true });
  assert.deepEqual(db.rows[0], {
    install_id: "install-1",
    event: "playback_start",
    app_version: null,
    flavor: null,
    player: null,
    duration_ms: null,
    error_code: null,
    meta: null,
  });
});

test("POST /v1/events rejects non-object JSON and missing required fields with 400", async () => {
  const db = createMockDb();

  const arrayRes = await worker.fetch(
    makeRequest("/v1/events", {
      method: "POST",
      body: [{ install_id: "1", event: "e" }],
    }),
    { DB: db }
  );
  assert.equal(arrayRes.status, 400);
  assert.deepEqual(await arrayRes.json(), {
    ok: false,
    error: "Expected JSON object",
  });

  const missingRes = await worker.fetch(
    makeRequest("/v1/events", {
      method: "POST",
      body: { install_id: "   ", event: "app_open" },
    }),
    { DB: db }
  );
  assert.equal(missingRes.status, 400);
  assert.deepEqual(await missingRes.json(), {
    ok: false,
    error: "install_id and event are required",
  });

  assert.equal(db.rows.length, 0);
});

test("POST /v1/events returns 400 on malformed JSON", async () => {
  const db = createMockDb();
  const res = await worker.fetch(
    makeRequest("/v1/events", {
      method: "POST",
      body: "{not-valid-json",
    }),
    { DB: db }
  );

  assert.equal(res.status, 400);
  assert.deepEqual(await res.json(), {
    ok: false,
    error: "Invalid JSON",
  });
  assert.equal(db.rows.length, 0);
});

test("POST /v1/events returns 500 when D1 insert fails", async () => {
  const db = createMockDb({ shouldThrow: true });
  const res = await worker.fetch(
    makeRequest("/v1/events", {
      method: "POST",
      body: { install_id: "install-1", event: "app_open" },
    }),
    { DB: db }
  );

  assert.equal(res.status, 500);
  assert.deepEqual(await res.json(), {
    ok: false,
    error: "Storage error",
  });
});

test("Unknown route returns 404", async () => {
  const db = createMockDb();
  const res = await worker.fetch(makeRequest("/v1/unknown"), { DB: db });

  assert.equal(res.status, 404);
  assert.deepEqual(await res.json(), {
    ok: false,
    error: "Not found",
  });
});

test("POST /v1/logs scrubs PII, secrets, paths, URLs, and blocked meta keys", async () => {
  const db = createMockDb();
  const fakeBotToken = "123456789:ABCDEFGHIJKLMNOPQRSTUVWXYZabcdef123";
  const fakeJwt = [
    "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9",
    "eyJzdWIiOiIxMjM0NTY3ODkwIn0",
    "dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U",
  ].join(".");

  const res = await worker.fetch(
    makeRequest("/v1/logs", {
      method: "POST",
      body: {
        install_id: "inst-1",
        platform: "backend",
        app_version: "1.2.3",
        context_info: [
          "Opening /home/alice/secret/file.mp4",
          { url: "https://user:pass@example.com/api?token=abc123&x=1" },
        ],
        logs: [
          {
            level: "error",
            component: "tg_client",
            error_code: "AUTH_FAIL",
            message: `Failed bot=${fakeBotToken} auth=Bearer secret-bearer-token-value jwt=${fakeJwt} email=alice@example.com phone=+14155551234 chat_id=-1001234567890 user_id=987654321`,
            stack: "at C:\\Users\\Alice\\app\\main.js:42:10\nat /home/alice/app/server.py:99",
            meta: {
              api_key: "super-secret-key",
              chat_id: 123456789,
              safe_flag: true,
              note: "contact bob@example.org",
            },
          },
        ],
      },
    }),
    { DB: db }
  );

  assert.equal(res.status, 202);
  assert.deepEqual(await res.json(), { ok: true, ingested: 1, groups: 1 });
  assert.equal(db.logSamples.length, 1);

  const sample = db.logSamples[0];
  assert.ok(!sample.message.includes(fakeBotToken));
  assert.ok(!sample.message.includes("secret-bearer-token-value"));
  assert.ok(!sample.message.includes(fakeJwt));
  assert.ok(!sample.message.includes("alice@example.com"));
  assert.ok(!sample.message.includes("+14155551234"));
  assert.ok(!sample.message.includes("-1001234567890"));
  assert.ok(!sample.message.includes("987654321"));

  assert.ok(!sample.stack.includes("C:\\Users\\Alice"));
  assert.ok(!sample.stack.includes("/home/alice"));

  const ctx = JSON.parse(sample.context_info);
  assert.ok(!ctx[0].includes("/home/alice"));
  assert.ok(!ctx[1].url.includes("user:pass"));
  assert.ok(!ctx[1].url.includes("abc123"));

  const meta = JSON.parse(sample.meta);
  assert.equal(meta.api_key, "[REDACTED]");
  assert.equal(meta.chat_id, "[REDACTED]");
  assert.equal(meta.safe_flag, true);
  assert.ok(!meta.note.includes("bob@example.org"));
});

test("POST /v1/logs deduplicates by deterministic fingerprint and skips grouping for info logs", async () => {
  const db = createMockDb();

  const res = await worker.fetch(
    makeRequest("/v1/logs", {
      method: "POST",
      body: {
        install_id: "inst-1",
        platform: "rust",
        app_version: "1.0.0",
        logs: [
          {
            level: "info",
            component: "player",
            message: "Started playback",
            created_at: "2026-12-26T10:00:00Z",
          },
          {
            level: "error",
            component: "decoder",
            error_code: "SEGFAULT",
            message:
              "Crash at 0xdeadbeef req=550e8400-e29b-41d4-a716-446655440000 file.rs:123:4 id=987654",
            created_at: "2026-12-26T10:01:00Z",
          },
          {
            level: "error",
            component: "decoder",
            error_code: "SEGFAULT",
            message:
              "Crash at 0x1234abcd req=aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee file.rs:999:8 id=112233",
            created_at: "2026-12-26T10:02:00Z",
          },
        ],
      },
    }),
    { DB: db }
  );

  assert.equal(res.status, 202);
  assert.deepEqual(await res.json(), { ok: true, ingested: 3, groups: 1 });
  assert.equal(db.logSamples.length, 3);
  assert.equal(db.errorGroups.size, 1);

  const [group] = Array.from(db.errorGroups.values());
  assert.match(group.fingerprint, /^[0-9a-f]{64}$/);
  assert.equal(group.occurrences, 2);
  assert.equal(group.status, "pending");
  assert.equal(group.last_seen_at, "2026-12-26T10:02:00Z");
});

test("POST /v1/logs reopens merged group only when new app_version differs", async () => {
  const db = createMockDb();
  const env = { DB: db, TELEMETRY_ADMIN_TOKEN: "top-secret-token" };

  await worker.fetch(
    makeRequest("/v1/logs", {
      method: "POST",
      body: {
        install_id: "inst-1",
        platform: "android",
        app_version: "1.0.0",
        logs: [{ level: "crash", component: "ui", error_code: "NPE", message: "Null view" }],
      },
    }),
    env
  );
  const [fp] = Array.from(db.errorGroups.keys());

  // Mark group as merged
  const mergeRes = await worker.fetch(
    makeRequest(`/v1/agent/issues/${fp}/status`, {
      method: "POST",
      headers: { Authorization: "Bearer top-secret-token" },
      body: { status: "merged", pr_url: "https://github.com/org/repo/pull/1" },
    }),
    env
  );
  assert.equal(mergeRes.status, 200);
  assert.equal(db.errorGroups.get(fp).status, "merged");

  // Same version -> stays merged
  await worker.fetch(
    makeRequest("/v1/logs", {
      method: "POST",
      body: {
        install_id: "inst-2",
        platform: "android",
        app_version: "1.0.0",
        logs: [{ level: "crash", component: "ui", error_code: "NPE", message: "Null view" }],
      },
    }),
    env
  );
  assert.equal(db.errorGroups.get(fp).status, "merged");
  assert.equal(db.errorGroups.get(fp).occurrences, 2);

  // Newer version -> reopens to pending
  await worker.fetch(
    makeRequest("/v1/logs", {
      method: "POST",
      body: {
        install_id: "inst-3",
        platform: "android",
        app_version: "1.1.0",
        logs: [{ level: "crash", component: "ui", error_code: "NPE", message: "Null view" }],
      },
    }),
    env
  );
  assert.equal(db.errorGroups.get(fp).status, "pending");
  assert.equal(db.errorGroups.get(fp).occurrences, 3);
  assert.equal(db.errorGroups.get(fp).app_version, "1.1.0");
});

test("POST /v1/logs enforces size caps, log count cap, context_info cap, and enum validation", async () => {
  const db = createMockDb();

  // Over 64 KB body -> 413
  const bigRes = await worker.fetch(
    makeRequest("/v1/logs", {
      method: "POST",
      body: JSON.stringify({
        install_id: "inst-1",
        platform: "frontend",
        logs: [{ level: "error", message: "x".repeat(65 * 1024) }],
      }),
    }),
    { DB: db }
  );
  assert.equal(bigRes.status, 413);

  // Over 50 logs -> 400
  const manyLogsRes = await worker.fetch(
    makeRequest("/v1/logs", {
      method: "POST",
      body: {
        install_id: "inst-1",
        platform: "frontend",
        logs: Array.from({ length: 51 }, () => ({ level: "warn", message: "w" })),
      },
    }),
    { DB: db }
  );
  assert.equal(manyLogsRes.status, 400);

  // Over 30 context_info entries -> 400
  const manyCtxRes = await worker.fetch(
    makeRequest("/v1/logs", {
      method: "POST",
      body: {
        install_id: "inst-1",
        platform: "frontend",
        context_info: Array.from({ length: 31 }, (_, i) => `c${i}`),
        logs: [{ level: "warn", message: "w" }],
      },
    }),
    { DB: db }
  );
  assert.equal(manyCtxRes.status, 400);

  // Invalid platform -> 400
  const badPlatformRes = await worker.fetch(
    makeRequest("/v1/logs", {
      method: "POST",
      body: {
        install_id: "inst-1",
        platform: "ios",
        logs: [{ level: "warn", message: "w" }],
      },
    }),
    { DB: db }
  );
  assert.equal(badPlatformRes.status, 400);

  // Invalid level -> 400
  const badLevelRes = await worker.fetch(
    makeRequest("/v1/logs", {
      method: "POST",
      body: {
        install_id: "inst-1",
        platform: "backend",
        logs: [{ level: "debug", message: "d" }],
      },
    }),
    { DB: db }
  );
  assert.equal(badLevelRes.status, 400);
});

test("Agent endpoints fail closed when admin token is missing or mismatched", async () => {
  const db = createMockDb();

  // Missing env.TELEMETRY_ADMIN_TOKEN -> 503
  const noConfigGet = await worker.fetch(
    makeRequest("/v1/agent/issues", {
      headers: { Authorization: "Bearer anything" },
    }),
    { DB: db }
  );
  assert.equal(noConfigGet.status, 503);

  const noConfigPost = await worker.fetch(
    makeRequest("/v1/agent/issues/abc/status", {
      method: "POST",
      headers: { Authorization: "Bearer anything" },
      body: { status: "ignored" },
    }),
    { DB: db }
  );
  assert.equal(noConfigPost.status, 503);

  // Missing Authorization header -> 401
  const noHeader = await worker.fetch(makeRequest("/v1/agent/issues"), {
    DB: db,
    TELEMETRY_ADMIN_TOKEN: "secret-123",
  });
  assert.equal(noHeader.status, 401);

  // Wrong token -> 401
  const wrongToken = await worker.fetch(
    makeRequest("/v1/agent/issues", {
      headers: { Authorization: "Bearer wrong-123" },
    }),
    { DB: db, TELEMETRY_ADMIN_TOKEN: "secret-123" }
  );
  assert.equal(wrongToken.status, 401);
});

test("GET /v1/agent/issues returns groups with up to 3 recent samples and POST status updates group", async () => {
  const db = createMockDb();
  const env = { DB: db, TELEMETRY_ADMIN_TOKEN: "agent-secret" };

  // Ingest 4 identical errors so we verify the 3-sample cap
  await worker.fetch(
    makeRequest("/v1/logs", {
      method: "POST",
      body: {
        install_id: "inst-1",
        platform: "backend",
        app_version: "2.0.0",
        logs: [1, 2, 3, 4].map((n) => ({
          level: "error",
          component: "api",
          error_code: "TIMEOUT",
          message: "Upstream timed out",
          created_at: `2026-12-26T12:0${n}:00Z`,
        })),
      },
    }),
    env
  );

  const issuesRes = await worker.fetch(
    makeRequest("/v1/agent/issues?status=pending&limit=20", {
      headers: { Authorization: "Bearer agent-secret" },
    }),
    env
  );
  assert.equal(issuesRes.status, 200);
  const issuesBody = await issuesRes.json();
  assert.equal(issuesBody.ok, true);
  assert.equal(issuesBody.issues.length, 1);
  assert.equal(issuesBody.issues[0].occurrences, 4);
  assert.equal(issuesBody.issues[0].samples.length, 3);
  assert.equal(
    issuesBody.issues[0].samples[0].created_at,
    "2026-12-26T12:04:00Z"
  );

  const fp = issuesBody.issues[0].fingerprint;

  // Invalid status -> 400
  const badStatusRes = await worker.fetch(
    makeRequest(`/v1/agent/issues/${fp}/status`, {
      method: "POST",
      headers: { Authorization: "Bearer agent-secret" },
      body: { status: "closed" },
    }),
    env
  );
  assert.equal(badStatusRes.status, 400);

  // Unknown fingerprint -> 404
  const missingFpRes = await worker.fetch(
    makeRequest("/v1/agent/issues/does-not-exist/status", {
      method: "POST",
      headers: { Authorization: "Bearer agent-secret" },
      body: { status: "ignored" },
    }),
    env
  );
  assert.equal(missingFpRes.status, 404);

  // Valid update -> 200
  const updateRes = await worker.fetch(
    makeRequest(`/v1/agent/issues/${fp}/status`, {
      method: "POST",
      headers: { Authorization: "Bearer agent-secret" },
      body: {
        status: "pr_opened",
        pr_url: "https://github.com/org/repo/pull/42",
        pr_note: "Added retry backoff",
      },
    }),
    env
  );
  assert.equal(updateRes.status, 200);
  assert.deepEqual(await updateRes.json(), {
    ok: true,
    fingerprint: fp,
    status: "pr_opened",
    pr_url: "https://github.com/org/repo/pull/42",
    pr_note: "Added retry backoff",
  });

  // Pending list is now empty, pr_opened list has 1
  const pendingAfter = await worker.fetch(
    makeRequest("/v1/agent/issues?status=pending", {
      headers: { Authorization: "Bearer agent-secret" },
    }),
    env
  );
  assert.equal((await pendingAfter.json()).issues.length, 0);

  const prOpenedAfter = await worker.fetch(
    makeRequest("/v1/agent/issues?status=pr_opened", {
      headers: { Authorization: "Bearer agent-secret" },
    }),
    env
  );
  assert.equal((await prOpenedAfter.json()).issues.length, 1);
});
