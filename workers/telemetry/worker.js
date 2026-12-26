const MAX_BODY_BYTES = 16 * 1024;
const MAX_LOGS_BODY_BYTES = 64 * 1024;
const MAX_LOGS_PER_BATCH = 50;
const MAX_CONTEXT_INFO = 30;
const MAX_DURATION_MS = 24 * 60 * 60 * 1000;
const MAX_META_BYTES = 4096;
const MAX_CONTEXT_BYTES = 8192;
const MAX_ISSUE_LIMIT = 100;
const DEFAULT_ISSUE_LIMIT = 20;
const SAMPLES_PER_ISSUE = 3;

const VALID_PLATFORMS = new Set(["backend", "rust", "frontend", "android"]);
const VALID_LEVELS = new Set(["info", "warn", "error", "crash"]);
const GROUPED_LEVELS = new Set(["warn", "error", "crash"]);
const VALID_ISSUE_STATUSES = new Set([
  "pending",
  "pr_opened",
  "merged",
  "ignored",
  "needs_review",
]);

const BLOCKED_META_KEY_EXACT = new Set([
  "token",
  "bot_token",
  "access_token",
  "refresh_token",
  "api_key",
  "apikey",
  "api_hash",
  "secret",
  "password",
  "passwd",
  "authorization",
  "auth",
  "cookie",
  "set-cookie",
  "session",
  "session_string",
  "phone",
  "phone_number",
  "email",
  "chat_id",
  "user_id",
  "peer_id",
  "from_id",
  "sender_id",
  "tg_id",
  "telegram_id",
  "username",
  "first_name",
  "last_name",
  "file_path",
  "path",
  "ip",
  "ip_address",
]);

const BLOCKED_META_KEY_PATTERN =
  /(token|secret|password|passwd|auth|cookie|session|api[_-]?key|api[_-]?hash|credential|private[_-]?key)/i;

const CORS_HEADERS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
  "Access-Control-Allow-Headers": "Content-Type",
};

const ADMIN_CORS_HEADERS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
  "Access-Control-Allow-Headers": "Content-Type, Authorization",
};

const textEncoder = new TextEncoder();

function jsonResponse(body, status = 200, corsHeaders = CORS_HEADERS) {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "Content-Type": "application/json",
      ...corsHeaders,
    },
  });
}

function clampString(value, maxLen = 256) {
  // normalize empty or non-string fields to null so d1 rows stay predictable
  if (typeof value !== "string") return null;
  const trimmed = value.trim();
  if (!trimmed) return null;
  return trimmed.slice(0, maxLen);
}

function scrubText(value) {
  if (typeof value !== "string") return value;
  let out = value;

  // Telegram bot tokens: <digits>:<30+ base64url chars>
  out = out.replace(/\b\d{6,12}:[A-Za-z0-9_-]{30,}\b/g, "[TELEGRAM_BOT_TOKEN]");

  // JWT tokens (3 dot-separated base64url segments starting with eyJ)
  out = out.replace(
    /\beyJ[A-Za-z0-9_-]+\.eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\b/g,
    "[JWT]"
  );

  // Bearer tokens in text
  out = out.replace(
    /\bBearer\s+[A-Za-z0-9._~+/=-]{8,}\b/gi,
    "Bearer [TOKEN]"
  );

  // URLs with embedded credentials (user:pass@host) or query strings
  out = out.replace(/([a-z][a-z0-9+.-]*:\/\/)([^/\s:@]+:[^/\s@]+@)/gi, "$1[AUTH]@");
  out = out.replace(
    /([a-z][a-z0-9+.-]*:\/\/[^\s?#"'`<>]+)\?[^\s#"'`<>]*/gi,
    "$1?[REDACTED]"
  );

  // Email addresses
  out = out.replace(
    /\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b/g,
    "[EMAIL]"
  );

  // Phone numbers (international +... and formatted numbers)
  out = out.replace(/(?<!\w)\+\d{7,15}\b/g, "[PHONE]");
  out = out.replace(
    /(?<!\w)(?:\+?\d{1,3}[\s.-])?(?:\(\d{2,4}\)|\d{2,4})[\s.-]\d{3,4}[\s.-]\d{3,4}(?!\w)/g,
    "[PHONE]"
  );

  // Key-value Telegram/user/chat IDs
  out = out.replace(
    /\b(chat_id|user_id|peer_id|from_id|sender_id|tg_id|telegram_id)(\s*[:=]\s*)-?\d{5,}\b/gi,
    "$1$2[ID]"
  );

  // Telegram supergroup/channel IDs (-100xxxxxxxxxx)
  out = out.replace(/(?<![A-Za-z0-9_])-100\d{7,}\b/g, "[CHAT_ID]");

  // Absolute file paths (Windows and common Unix prefixes)
  out = out.replace(/[A-Za-z]:\\[^\s"'`,;)\]]+/g, "[PATH]");
  out = out.replace(
    /(?:\/(?:home|Users|root|tmp|var|etc|opt|mnt|media|data\/data|storage\/emulated))\b[^\s"'`,;)\]]*/g,
    "[PATH]"
  );

  return out;
}

function isBlockedMetaKey(key) {
  const normalized = String(key).trim().toLowerCase();
  return (
    BLOCKED_META_KEY_EXACT.has(normalized) ||
    BLOCKED_META_KEY_PATTERN.test(normalized)
  );
}

function scrubValue(value, depth = 0) {
  if (depth > 6) return "[TRUNCATED]";
  if (typeof value === "string") return scrubText(value);
  if (
    value === null ||
    typeof value === "number" ||
    typeof value === "boolean"
  ) {
    return value;
  }
  if (Array.isArray(value)) {
    return value.map((item) => scrubValue(item, depth + 1));
  }
  if (typeof value === "object") {
    const cleaned = {};
    for (const [k, v] of Object.entries(value)) {
      cleaned[k] = isBlockedMetaKey(k) ? "[REDACTED]" : scrubValue(v, depth + 1);
    }
    return cleaned;
  }
  return null;
}

function normalizeMessageTemplate(message) {
  if (typeof message !== "string") return "";
  let tpl = message;
  // UUIDs
  tpl = tpl.replace(
    /\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\b/gi,
    "<UUID>"
  );
  // Hex addresses (0x...) and long hex blobs
  tpl = tpl.replace(/\b0x[0-9a-f]+\b/gi, "<HEX>");
  tpl = tpl.replace(/\b[0-9a-f]{16,}\b/gi, "<HEX>");
  // Line and column numbers
  tpl = tpl.replace(/\bline\s+\d+\b/gi, "line <LINE>");
  tpl = tpl.replace(/:\d+(?::\d+)?\b/g, ":<LINE>");
  // Large digits (4+ digits, optionally negative)
  tpl = tpl.replace(/(?<![A-Za-z0-9_])-?\d{4,}(?![A-Za-z0-9_])/g, "<NUM>");
  return tpl.replace(/\s+/g, " ").trim().toLowerCase();
}

async function computeFingerprint({ platform, component, errorCode, message }) {
  const input = [
    String(platform || "").trim().toLowerCase(),
    String(component || "unknown").trim().toLowerCase(),
    String(errorCode || "").trim().toLowerCase(),
    normalizeMessageTemplate(message),
  ].join("|");
  const digest = await crypto.subtle.digest("SHA-256", textEncoder.encode(input));
  const bytes = new Uint8Array(digest);
  let hex = "";
  for (let i = 0; i < bytes.length; i++) {
    hex += bytes[i].toString(16).padStart(2, "0");
  }
  return hex;
}

function constantTimeEqual(a, b) {
  const aBytes = textEncoder.encode(a);
  const bBytes = textEncoder.encode(b);
  const maxLen = Math.max(aBytes.length, bBytes.length);
  let diff = aBytes.length ^ bBytes.length;
  for (let i = 0; i < maxLen; i++) {
    diff |= (aBytes[i] || 0) ^ (bBytes[i] || 0);
  }
  return diff === 0;
}

function checkAdminAuth(request, env) {
  const configured = env && env.TELEMETRY_ADMIN_TOKEN;
  if (typeof configured !== "string" || configured.length === 0) {
    return jsonResponse(
      { ok: false, error: "Admin auth not configured" },
      503,
      ADMIN_CORS_HEADERS
    );
  }
  const authHeader = request.headers.get("Authorization") || "";
  if (!authHeader.startsWith("Bearer ")) {
    return jsonResponse({ ok: false, error: "Unauthorized" }, 401, ADMIN_CORS_HEADERS);
  }
  const provided = authHeader.slice("Bearer ".length);
  if (!provided || !constantTimeEqual(provided, configured)) {
    return jsonResponse({ ok: false, error: "Unauthorized" }, 401, ADMIN_CORS_HEADERS);
  }
  return null;
}

async function readJsonBody(request, maxBytes, corsHeaders = CORS_HEADERS) {
  const contentLength = Number(request.headers.get("Content-Length") || "0");
  // check content-length early, then re-check actual body size in case the header lied
  if (Number.isFinite(contentLength) && contentLength > maxBytes) {
    return {
      error: jsonResponse({ ok: false, error: "Payload too large" }, 413, corsHeaders),
    };
  }

  let rawBody;
  try {
    rawBody = await request.text();
  } catch {
    return {
      error: jsonResponse(
        { ok: false, error: "Failed to read request body" },
        400,
        corsHeaders
      ),
    };
  }

  if (rawBody.length > maxBytes || textEncoder.encode(rawBody).byteLength > maxBytes) {
    return {
      error: jsonResponse({ ok: false, error: "Payload too large" }, 413, corsHeaders),
    };
  }

  let payload;
  try {
    payload = JSON.parse(rawBody);
  } catch {
    return {
      error: jsonResponse({ ok: false, error: "Invalid JSON" }, 400, corsHeaders),
    };
  }

  if (!payload || typeof payload !== "object" || Array.isArray(payload)) {
    return {
      error: jsonResponse(
        { ok: false, error: "Expected JSON object" },
        400,
        corsHeaders
      ),
    };
  }

  return { payload };
}

function serializeScrubbedObject(value, maxBytes) {
  if (!value || typeof value !== "object" || Array.isArray(value)) return null;
  const serialized = JSON.stringify(scrubValue(value));
  if (serialized.length > maxBytes) return null;
  return serialized;
}

function serializeContextInfo(value) {
  if (!Array.isArray(value)) return { value: null };
  if (value.length > MAX_CONTEXT_INFO) {
    return { error: `context_info exceeds max of ${MAX_CONTEXT_INFO}` };
  }
  const scrubbed = scrubValue(value);
  const serialized = JSON.stringify(scrubbed);
  if (serialized.length > MAX_CONTEXT_BYTES) {
    return { value: serialized.slice(0, MAX_CONTEXT_BYTES) };
  }
  return { value: serialized };
}

async function handleEvents(request, env) {
  const { payload, error } = await readJsonBody(request, MAX_BODY_BYTES);
  if (error) return error;

  const installId = clampString(payload.install_id, 64);
  const event = clampString(payload.event, 128);
  if (!installId || !event) {
    return jsonResponse(
      { ok: false, error: "install_id and event are required" },
      400
    );
  }

  const appVersion = clampString(payload.app_version, 64);
  const flavor = clampString(payload.flavor, 32);
  const player = clampString(payload.player, 64);
  const errorCode = clampString(payload.error_code, 128);
  const durationMs =
    typeof payload.duration_ms === "number" &&
    Number.isFinite(payload.duration_ms) &&
    payload.duration_ms >= 0 &&
    payload.duration_ms <= MAX_DURATION_MS
      ? Math.round(payload.duration_ms)
      : null;

  let metaJson = null;
  // drop oversized meta blobs instead of rejecting the whole telemetry event
  if (
    payload.meta &&
    typeof payload.meta === "object" &&
    !Array.isArray(payload.meta)
  ) {
    const serialized = JSON.stringify(payload.meta);
    if (serialized.length <= MAX_META_BYTES) {
      metaJson = serialized;
    }
  }

  try {
    await env.DB.prepare(
      `INSERT INTO telemetry_events
        (install_id, event, app_version, flavor, player, duration_ms, error_code, meta)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?)`
    )
      .bind(
        installId,
        event,
        appVersion,
        flavor,
        player,
        durationMs,
        errorCode,
        metaJson
      )
      .run();
  } catch {
    return jsonResponse({ ok: false, error: "Storage error" }, 500);
  }

  return jsonResponse({ ok: true }, 202);
}

async function handleLogs(request, env) {
  const { payload, error } = await readJsonBody(request, MAX_LOGS_BODY_BYTES);
  if (error) return error;

  const installId = clampString(payload.install_id, 64);
  const platform = clampString(payload.platform, 32)?.toLowerCase() || null;
  if (!installId || !platform || !VALID_PLATFORMS.has(platform)) {
    return jsonResponse(
      { ok: false, error: "install_id and valid platform are required" },
      400
    );
  }

  if (!Array.isArray(payload.logs)) {
    return jsonResponse({ ok: false, error: "logs must be an array" }, 400);
  }
  if (payload.logs.length > MAX_LOGS_PER_BATCH) {
    return jsonResponse(
      { ok: false, error: `logs exceeds max of ${MAX_LOGS_PER_BATCH}` },
      400
    );
  }

  const batchAppVersion = clampString(payload.app_version, 64);
  const batchFlavor = clampString(payload.flavor, 32);
  const batchContext = serializeContextInfo(payload.context_info);
  if (batchContext.error) {
    return jsonResponse({ ok: false, error: batchContext.error }, 400);
  }

  const now = new Date().toISOString();
  const prepared = [];
  for (const entry of payload.logs) {
    if (!entry || typeof entry !== "object" || Array.isArray(entry)) {
      return jsonResponse(
        { ok: false, error: "Each log entry must be an object" },
        400
      );
    }

    const level = clampString(entry.level, 16)?.toLowerCase() || null;
    if (!level || !VALID_LEVELS.has(level)) {
      return jsonResponse(
        { ok: false, error: "Each log entry must have a valid level" },
        400
      );
    }

    const component = clampString(entry.component, 128) || "unknown";
    const errorCode = clampString(entry.error_code, 128);
    const appVersion = clampString(entry.app_version, 64) || batchAppVersion;
    const flavor = clampString(entry.flavor, 32) || batchFlavor;
    const rawMessage = typeof entry.message === "string" ? entry.message : "";
    const message = clampString(scrubText(rawMessage), 2000);
    const stack =
      typeof entry.stack === "string"
        ? clampString(scrubText(entry.stack), 8000)
        : null;

    let contextJson = batchContext.value;
    if (entry.context_info !== undefined) {
      const entryContext = serializeContextInfo(entry.context_info);
      if (entryContext.error) {
        return jsonResponse({ ok: false, error: entryContext.error }, 400);
      }
      contextJson = entryContext.value;
    }

    const metaJson = serializeScrubbedObject(entry.meta, MAX_META_BYTES);
    const createdAt = clampString(entry.created_at, 64) || now;
    const fingerprint = await computeFingerprint({
      platform,
      component,
      errorCode,
      message: message || "",
    });

    prepared.push({
      fingerprint,
      installId,
      platform,
      appVersion,
      flavor,
      level,
      component,
      errorCode,
      message,
      stack,
      contextJson,
      metaJson,
      createdAt,
    });
  }

  const touchedGroups = new Set();
  try {
    for (const row of prepared) {
      await env.DB.prepare(
        `INSERT INTO log_samples
          (fingerprint, install_id, platform, app_version, flavor, level, component, error_code, message, stack, context_info, meta, created_at)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
      )
        .bind(
          row.fingerprint,
          row.installId,
          row.platform,
          row.appVersion,
          row.flavor,
          row.level,
          row.component,
          row.errorCode,
          row.message,
          row.stack,
          row.contextJson,
          row.metaJson,
          row.createdAt
        )
        .run();

      if (GROUPED_LEVELS.has(row.level)) {
        await env.DB.prepare(
          `INSERT INTO error_groups
            (fingerprint, platform, component, error_code, level, sample_message, sample_stack, occurrences, status, pr_url, pr_note, first_seen_at, last_seen_at, app_version)
           VALUES (?, ?, ?, ?, ?, ?, ?, 1, 'pending', NULL, NULL, ?, ?, ?)
           ON CONFLICT(fingerprint) DO UPDATE SET
             occurrences = error_groups.occurrences + 1,
             last_seen_at = excluded.last_seen_at,
             level = excluded.level,
             sample_message = COALESCE(excluded.sample_message, error_groups.sample_message),
             sample_stack = COALESCE(excluded.sample_stack, error_groups.sample_stack),
             status = CASE
               WHEN error_groups.status = 'merged'
                 AND excluded.app_version IS NOT NULL
                 AND (error_groups.app_version IS NULL OR error_groups.app_version != excluded.app_version)
               THEN 'pending'
               ELSE error_groups.status
             END,
             app_version = COALESCE(excluded.app_version, error_groups.app_version)`
        )
          .bind(
            row.fingerprint,
            row.platform,
            row.component,
            row.errorCode,
            row.level,
            row.message,
            row.stack,
            row.createdAt,
            row.createdAt,
            row.appVersion
          )
          .run();
        touchedGroups.add(row.fingerprint);
      }
    }
  } catch {
    return jsonResponse({ ok: false, error: "Storage error" }, 500);
  }

  return jsonResponse(
    { ok: true, ingested: prepared.length, groups: touchedGroups.size },
    202
  );
}

async function handleGetAgentIssues(request, env, url) {
  const authError = checkAdminAuth(request, env);
  if (authError) return authError;

  const statusParam = (url.searchParams.get("status") || "pending")
    .trim()
    .toLowerCase();
  if (!VALID_ISSUE_STATUSES.has(statusParam)) {
    return jsonResponse(
      { ok: false, error: "Invalid status filter" },
      400,
      ADMIN_CORS_HEADERS
    );
  }

  const rawLimit = Number(url.searchParams.get("limit"));
  const limit =
    Number.isFinite(rawLimit) && rawLimit > 0
      ? Math.min(Math.floor(rawLimit), MAX_ISSUE_LIMIT)
      : DEFAULT_ISSUE_LIMIT;

  try {
    const groupsResult = await env.DB.prepare(
      `SELECT fingerprint, platform, component, error_code, level, sample_message, sample_stack, occurrences, status, pr_url, pr_note, first_seen_at, last_seen_at, app_version
       FROM error_groups
       WHERE status = ?
       ORDER BY last_seen_at DESC
       LIMIT ?`
    )
      .bind(statusParam, limit)
      .all();

    const groups = Array.isArray(groupsResult?.results)
      ? groupsResult.results
      : [];

    const issues = [];
    for (const group of groups) {
      const samplesResult = await env.DB.prepare(
        `SELECT id, fingerprint, install_id, platform, app_version, flavor, level, component, error_code, message, stack, context_info, meta, created_at
         FROM log_samples
         WHERE fingerprint = ?
         ORDER BY created_at DESC, id DESC
         LIMIT ?`
      )
        .bind(group.fingerprint, SAMPLES_PER_ISSUE)
        .all();

      issues.push({
        ...group,
        samples: Array.isArray(samplesResult?.results)
          ? samplesResult.results
          : [],
      });
    }

    return jsonResponse({ ok: true, issues }, 200, ADMIN_CORS_HEADERS);
  } catch {
    return jsonResponse(
      { ok: false, error: "Storage error" },
      500,
      ADMIN_CORS_HEADERS
    );
  }
}

async function handleUpdateIssueStatus(request, env, rawFingerprint) {
  const authError = checkAdminAuth(request, env);
  if (authError) return authError;

  let fingerprint;
  try {
    fingerprint = clampString(decodeURIComponent(rawFingerprint), 128);
  } catch {
    return jsonResponse(
      { ok: false, error: "Invalid fingerprint" },
      400,
      ADMIN_CORS_HEADERS
    );
  }
  if (!fingerprint) {
    return jsonResponse(
      { ok: false, error: "Invalid fingerprint" },
      400,
      ADMIN_CORS_HEADERS
    );
  }

  const { payload, error } = await readJsonBody(
    request,
    MAX_BODY_BYTES,
    ADMIN_CORS_HEADERS
  );
  if (error) return error;

  const status = clampString(payload.status, 32)?.toLowerCase() || null;
  if (!status || !VALID_ISSUE_STATUSES.has(status)) {
    return jsonResponse(
      { ok: false, error: "Invalid status value" },
      400,
      ADMIN_CORS_HEADERS
    );
  }

  const prUrl =
    typeof payload.pr_url === "string"
      ? clampString(scrubText(payload.pr_url), 512)
      : null;
  const prNote =
    typeof payload.pr_note === "string"
      ? clampString(scrubText(payload.pr_note), 1000)
      : null;

  try {
    const result = await env.DB.prepare(
      `UPDATE error_groups
       SET status = ?, pr_url = ?, pr_note = ?
       WHERE fingerprint = ?`
    )
      .bind(status, prUrl, prNote, fingerprint)
      .run();

    if (result?.meta && result.meta.changes === 0) {
      return jsonResponse(
        { ok: false, error: "Issue not found" },
        404,
        ADMIN_CORS_HEADERS
      );
    }

    return jsonResponse(
      { ok: true, fingerprint, status, pr_url: prUrl, pr_note: prNote },
      200,
      ADMIN_CORS_HEADERS
    );
  } catch {
    return jsonResponse(
      { ok: false, error: "Storage error" },
      500,
      ADMIN_CORS_HEADERS
    );
  }
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);

    if (request.method === "OPTIONS") {
      const headers = url.pathname.startsWith("/v1/agent/")
        ? ADMIN_CORS_HEADERS
        : CORS_HEADERS;
      return new Response(null, { status: 204, headers });
    }

    if (request.method === "GET" && url.pathname === "/v1/health") {
      return jsonResponse({ ok: true, service: "tpotg-telemetry" }, 200);
    }

    if (request.method === "POST" && url.pathname === "/v1/events") {
      return handleEvents(request, env);
    }

    if (request.method === "POST" && url.pathname === "/v1/logs") {
      return handleLogs(request, env);
    }

    if (request.method === "GET" && url.pathname === "/v1/agent/issues") {
      return handleGetAgentIssues(request, env, url);
    }

    const statusMatch = url.pathname.match(/^\/v1\/agent\/issues\/([^/]+)\/status$/);
    if (request.method === "POST" && statusMatch) {
      return handleUpdateIssueStatus(request, env, statusMatch[1]);
    }

    return jsonResponse({ ok: false, error: "Not found" }, 404);
  },
};
