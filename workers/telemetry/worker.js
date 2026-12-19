const CORS_HEADERS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
  "Access-Control-Allow-Headers": "Content-Type",
};

function jsonResponse(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "Content-Type": "application/json",
      ...CORS_HEADERS,
    },
  });
}

function clampString(value, maxLen = 256) {
  if (typeof value !== "string") return null;
  const trimmed = value.trim();
  if (!trimmed) return null;
  return trimmed.slice(0, maxLen);
}

export default {
  async fetch(request, env) {
    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: CORS_HEADERS });
    }

    const url = new URL(request.url);

    if (request.method === "GET" && url.pathname === "/v1/health") {
      return jsonResponse({ ok: true, service: "tpotg-telemetry" }, 200);
    }

    if (request.method === "POST" && url.pathname === "/v1/events") {
      let payload;
      try {
        payload = await request.json();
      } catch {
        return jsonResponse({ ok: false, error: "Invalid JSON" }, 400);
      }

      if (!payload || typeof payload !== "object" || Array.isArray(payload)) {
        return jsonResponse({ ok: false, error: "Expected JSON object" }, 400);
      }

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
        typeof payload.duration_ms === "number" && Number.isFinite(payload.duration_ms)
          ? Math.round(payload.duration_ms)
          : null;

      let metaJson = null;
      if (
        payload.meta &&
        typeof payload.meta === "object" &&
        !Array.isArray(payload.meta)
      ) {
        const serialized = JSON.stringify(payload.meta);
        if (serialized.length <= 4096) {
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

    return jsonResponse({ ok: false, error: "Not found" }, 404);
  },
};
