/**
 * Anonymous, PII-scrubbed frontend error telemetry client.
 *
 * Matches the backend contract on workers/telemetry/worker.js:
 * POST https://tpotg-telemetry.nandhaalagesan.workers.dev/v1/logs
 */

export const TELEMETRY_ENDPOINT_DEFAULT =
  'https://tpotg-telemetry.nandhaalagesan.workers.dev/v1/logs';
export const TELEMETRY_ENABLED_KEY = 'tpotg_telemetry_enabled';
export const TELEMETRY_INSTALL_ID_KEY = 'tpotg_install_id';
export const MAX_CONTEXT_INFO = 30;
export const MAX_PENDING_LOGS = 50;
const FLUSH_DEBOUNCE_MS = 2500;
const FLUSH_TIMEOUT_MS = 4000;
const DEFAULT_APP_VERSION = '17.0.0';

export type TelemetryLevel = 'info' | 'warn' | 'error' | 'crash';

export interface TelemetryLogEntry {
  ts_ms: number;
  level: TelemetryLevel;
  component: string;
  error_code?: string;
  message: string;
  stack?: string;
  meta?: Record<string, unknown>;
}

export interface TelemetryContextInfoEntry {
  ts_ms: number;
  component: string;
  message: string;
}

export interface TelemetryLogsPayload {
  install_id: string;
  platform: 'frontend';
  app_version: string;
  logs: TelemetryLogEntry[];
  context_info: TelemetryContextInfoEntry[];
}

export interface StorageLike {
  getItem(key: string): string | null;
  setItem(key: string, value: string): void;
}

const BLOCKED_META_KEYS = new Set([
  'token',
  'bot_token',
  'access_token',
  'refresh_token',
  'auth_token',
  'api_hash',
  'api_id',
  'api_key',
  'authorization',
  'cookie',
  'set-cookie',
  'session',
  'session_id',
  'secret',
  'password',
  'passwd',
  'phone',
  'phone_number',
  'email',
  'chat_id',
  'user_id',
  'peer_id',
  'channel_id',
  'from_id',
  'sender_id',
  'owner_id',
  'account_id',
  'dialog_id',
  'filename',
  'file_name',
  'file_path',
  'path',
  'url',
  'stream_url',
  'headers',
  'body',
]);

// Regexes ordered from most specific secret patterns to general identifiers.
const BOT_TOKEN_RE = /\b\d{6,12}:[A-Za-z0-9_-]{25,}\b/g;
const JWT_RE = /\beyJ[A-Za-z0-9_-]{8,}\.eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\b/g;
const BEARER_RE = /\bBearer\s+[A-Za-z0-9._~+/=-]+/gi;
const URL_CREDENTIALS_RE = /(https?:\/\/)[^/\s@"'<>:]+:[^/\s@"'<>]+@/gi;
const STREAM_URL_RE = /\b(?:https?:\/\/[^\s"'<>]+)?\/api\/stream\/[^\s"'<>]*/gi;
const URL_QUERY_RE = /(https?:\/\/[^\s"'<>?]+)\?[^\s"'<>]+/gi;
const RELATIVE_QUERY_RE = /(\/[A-Za-z0-9_./-]*)\?(?=[^\s"'<>]*(?:token|sig|key|auth|hash|session|code)=)[^\s"'<>]+/gi;
const EMAIL_RE = /\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b/g;
const SECRET_KV_RE =
  /((?:["']?)(?:bot_token|access_token|refresh_token|auth_token|api_hash|api_key|authorization|token|password|passwd|secret|session_string|session)(?:["']?)\s*[:=]\s*(?:["']?))([^"'\s,&;}\]]+)/gi;
const ID_KV_RE =
  /((?:["']?)(?:chat_id|user_id|peer_id|channel_id|from_id|sender_id|owner_id|account_id|dialog_id)(?:["']?)\s*[:=]\s*(?:["']?))-?\d{4,}/gi;
const WIN_PATH_RE = /\b[A-Za-z]:\\(?:[^\s"'<>|]+\\)*[^\s"'<>|]*/g;
const POSIX_PATH_RE =
  /(^|[\s"'(=:,\[])\/(?:home|Users|root|var|tmp|opt|data|storage|mnt|media)\/[^\s"'<>)\],;]*/g;
const PHONE_INTL_RE = /(?<!\w)\+\d{1,3}[\s.-]?(?:\(?\d{2,4}\)?[\s.-]?){2,4}\d{2,4}(?!\w)/g;
const PHONE_KV_RE =
  /((?:["']?)(?:phone_number|phone|mobile|tel)(?:["']?)\s*[:=]\s*(?:["']?))\+?\d[\d\s().-]{6,}\d/gi;

const contextInfoBuffer: TelemetryContextInfoEntry[] = [];
const pendingLogsBuffer: TelemetryLogEntry[] = [];

let flushTimer: ReturnType<typeof setTimeout> | null = null;
let flushInFlight = false;
let listenersInstalled = false;

function getDefaultStorage(): StorageLike | null {
  try {
    if (typeof globalThis !== 'undefined' && 'localStorage' in globalThis) {
      return globalThis.localStorage;
    }
  } catch {
    // Accessing localStorage can throw in restricted contexts.
  }
  return null;
}

function getViteEnv(): Record<string, string | undefined> | undefined {
  try {
    return (import.meta as ImportMeta & { env?: Record<string, string | undefined> }).env;
  } catch {
    return undefined;
  }
}

export function getTelemetryEndpoint(): string {
  const env = getViteEnv();
  const raw = env?.VITE_TELEMETRY_ENDPOINT?.trim();
  return raw || TELEMETRY_ENDPOINT_DEFAULT;
}

export function getAppVersion(): string {
  const env = getViteEnv();
  return env?.VITE_APP_VERSION?.trim() || DEFAULT_APP_VERSION;
}

export function scrubText(raw: string, maxLen = 2000): string {
  if (typeof raw !== 'string') return '';
  let out = raw;
  out = out.replace(BOT_TOKEN_RE, '[REDACTED_BOT_TOKEN]');
  out = out.replace(JWT_RE, '[REDACTED_JWT]');
  out = out.replace(BEARER_RE, 'Bearer [REDACTED]');
  out = out.replace(URL_CREDENTIALS_RE, '$1[REDACTED]@');
  out = out.replace(STREAM_URL_RE, '[REDACTED_STREAM_URL]');
  out = out.replace(URL_QUERY_RE, '$1?[REDACTED]');
  out = out.replace(RELATIVE_QUERY_RE, '$1?[REDACTED]');
  out = out.replace(SECRET_KV_RE, '$1[REDACTED]');
  out = out.replace(ID_KV_RE, '$1[REDACTED_ID]');
  out = out.replace(EMAIL_RE, '[REDACTED_EMAIL]');
  out = out.replace(PHONE_KV_RE, '$1[REDACTED_PHONE]');
  out = out.replace(PHONE_INTL_RE, '[REDACTED_PHONE]');
  out = out.replace(WIN_PATH_RE, '[REDACTED_PATH]');
  out = out.replace(POSIX_PATH_RE, '$1[REDACTED_PATH]');
  if (out.length > maxLen) {
    out = out.slice(0, maxLen);
  }
  return out;
}

export function scrubMeta(
  meta?: Record<string, unknown> | null,
): Record<string, unknown> | undefined {
  if (!meta || typeof meta !== 'object' || Array.isArray(meta)) return undefined;
  const cleaned: Record<string, unknown> = {};
  let hasEntries = false;
  for (const [key, value] of Object.entries(meta)) {
    const normalizedKey = key.trim().toLowerCase();
    if (!normalizedKey || BLOCKED_META_KEYS.has(normalizedKey)) continue;
    if (typeof value === 'string') {
      cleaned[key] = scrubText(value, 256);
      hasEntries = true;
    } else if (typeof value === 'number' && Number.isFinite(value)) {
      cleaned[key] = value;
      hasEntries = true;
    } else if (typeof value === 'boolean') {
      cleaned[key] = value;
      hasEntries = true;
    }
  }
  return hasEntries ? cleaned : undefined;
}

export function isTelemetryEnabled(storage: StorageLike | null = getDefaultStorage()): boolean {
  try {
    if (!storage) return true;
    const raw = storage.getItem(TELEMETRY_ENABLED_KEY);
    if (raw === null || raw === undefined) return true;
    const normalized = String(raw).trim().toLowerCase();
    if (normalized === 'false' || normalized === '0' || normalized === 'off' || normalized === 'no') {
      return false;
    }
    return true;
  } catch {
    return true;
  }
}

export function setTelemetryEnabled(
  enabled: boolean,
  storage: StorageLike | null = getDefaultStorage(),
): void {
  try {
    if (storage) {
      storage.setItem(TELEMETRY_ENABLED_KEY, enabled ? 'true' : 'false');
    }
    if (!enabled) {
      pendingLogsBuffer.length = 0;
      contextInfoBuffer.length = 0;
      if (flushTimer !== null) {
        clearTimeout(flushTimer);
        flushTimer = null;
      }
    }
  } catch {
    // Never throw from telemetry controls.
  }
}

function generateUuidV4(): string {
  try {
    if (typeof globalThis !== 'undefined' && globalThis.crypto?.randomUUID) {
      return globalThis.crypto.randomUUID();
    }
  } catch {
    // Fall through to Math.random UUID v4 fallback.
  }
  return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, (c) => {
    const r = (Math.random() * 16) | 0;
    const v = c === 'x' ? r : (r & 0x3) | 0x8;
    return v.toString(16);
  });
}

export function getOrCreateInstallId(storage: StorageLike | null = getDefaultStorage()): string {
  try {
    if (storage) {
      const existing = storage.getItem(TELEMETRY_INSTALL_ID_KEY);
      if (existing && existing.trim()) {
        return existing.trim().slice(0, 64);
      }
      const next = generateUuidV4();
      storage.setItem(TELEMETRY_INSTALL_ID_KEY, next);
      return next;
    }
  } catch {
    // Fall through to ephemeral UUID.
  }
  return generateUuidV4();
}

export function buildLogsPayload(params: {
  installId: string;
  appVersion?: string;
  logs: TelemetryLogEntry[];
  contextInfo?: TelemetryContextInfoEntry[];
}): TelemetryLogsPayload {
  const safeInstallId = String(params.installId || '').trim().slice(0, 64) || 'unknown';
  const safeAppVersion = String(params.appVersion || getAppVersion()).trim().slice(0, 64);
  const safeContextInfo = (params.contextInfo || [])
    .slice(-MAX_CONTEXT_INFO)
    .map((entry) => ({
      ts_ms: Number.isFinite(entry.ts_ms) ? Math.round(entry.ts_ms) : Date.now(),
      component: scrubText(String(entry.component || 'frontend'), 64) || 'frontend',
      message: scrubText(String(entry.message || ''), 512),
    }));

  const safeLogs = (params.logs || []).slice(-MAX_PENDING_LOGS).map((entry) => {
    const level: TelemetryLevel =
      entry.level === 'info' ||
      entry.level === 'warn' ||
      entry.level === 'error' ||
      entry.level === 'crash'
        ? entry.level
        : 'error';
    const out: TelemetryLogEntry = {
      ts_ms: Number.isFinite(entry.ts_ms) ? Math.round(entry.ts_ms) : Date.now(),
      level,
      component: scrubText(String(entry.component || 'frontend'), 64) || 'frontend',
      message: scrubText(String(entry.message || ''), 1024),
    };
    if (entry.error_code) {
      out.error_code = scrubText(String(entry.error_code), 128);
    }
    if (entry.stack) {
      out.stack = scrubText(String(entry.stack), 4000);
    }
    const cleanedMeta = scrubMeta(entry.meta);
    if (cleanedMeta) {
      out.meta = cleanedMeta;
    }
    return out;
  });

  return {
    install_id: safeInstallId,
    platform: 'frontend',
    app_version: safeAppVersion,
    logs: safeLogs,
    context_info: safeContextInfo,
  };
}

function pushBounded<T>(buffer: T[], item: T, maxLen: number): void {
  buffer.push(item);
  if (buffer.length > maxLen) {
    buffer.splice(0, buffer.length - maxLen);
  }
}

export function resetTelemetryBuffers(): void {
  contextInfoBuffer.length = 0;
  pendingLogsBuffer.length = 0;
  if (flushTimer !== null) {
    clearTimeout(flushTimer);
    flushTimer = null;
  }
}

export function getTelemetryBufferCounts(): { contextInfo: number; pendingLogs: number } {
  return {
    contextInfo: contextInfoBuffer.length,
    pendingLogs: pendingLogsBuffer.length,
  };
}

export function recordTelemetryInfo(component: string, message: string): void {
  try {
    if (!isTelemetryEnabled()) return;
    pushBounded(
      contextInfoBuffer,
      {
        ts_ms: Date.now(),
        component: scrubText(String(component || 'frontend'), 64) || 'frontend',
        message: scrubText(String(message || ''), 512),
      },
      MAX_CONTEXT_INFO,
    );
  } catch {
    // Never throw from telemetry logging.
  }
}

function scheduleFlush(): void {
  if (flushTimer !== null) return;
  try {
    flushTimer = setTimeout(() => {
      flushTimer = null;
      void flushTelemetryLogs();
    }, FLUSH_DEBOUNCE_MS);
    if (
      flushTimer &&
      typeof flushTimer === 'object' &&
      'unref' in flushTimer &&
      typeof (flushTimer as { unref?: () => void }).unref === 'function'
    ) {
      (flushTimer as { unref: () => void }).unref();
    }
  } catch {
    flushTimer = null;
  }
}

export function recordTelemetryLog(entry: Omit<TelemetryLogEntry, 'ts_ms'> & { ts_ms?: number }): void {
  try {
    if (!isTelemetryEnabled()) return;
    if (entry.level === 'info') {
      recordTelemetryInfo(entry.component, entry.message);
      return;
    }
    const cleanEntry: TelemetryLogEntry = {
      ts_ms: entry.ts_ms ?? Date.now(),
      level: entry.level,
      component: scrubText(String(entry.component || 'frontend'), 64) || 'frontend',
      message: scrubText(String(entry.message || ''), 1024),
    };
    if (entry.error_code) {
      cleanEntry.error_code = scrubText(String(entry.error_code), 128);
    }
    if (entry.stack) {
      cleanEntry.stack = scrubText(String(entry.stack), 4000);
    }
    const cleanedMeta = scrubMeta(entry.meta);
    if (cleanedMeta) {
      cleanEntry.meta = cleanedMeta;
    }
    pushBounded(pendingLogsBuffer, cleanEntry, MAX_PENDING_LOGS);
    if (entry.level === 'crash') {
      void flushTelemetryLogs({ useBeacon: true });
    } else {
      scheduleFlush();
    }
  } catch {
    // Never throw from telemetry logging.
  }
}

export function captureTelemetryError(
  component: string,
  error: unknown,
  options?: {
    level?: 'warn' | 'error' | 'crash';
    errorCode?: string;
    meta?: Record<string, unknown>;
  },
): void {
  try {
    const isErrorObj = error instanceof Error;
    const message = isErrorObj
      ? `${error.name}: ${error.message}`
      : typeof error === 'string'
        ? error
        : 'Unexpected frontend error';
    const stack = isErrorObj ? error.stack : undefined;
    const errorCode = options?.errorCode || (isErrorObj ? error.name : undefined);
    recordTelemetryLog({
      level: options?.level || 'error',
      component,
      error_code: errorCode,
      message,
      stack,
      meta: options?.meta,
    });
  } catch {
    // Never throw from telemetry error capture.
  }
}

export async function flushTelemetryLogs(options?: { useBeacon?: boolean }): Promise<boolean> {
  try {
    if (!isTelemetryEnabled()) {
      resetTelemetryBuffers();
      return false;
    }
    if (pendingLogsBuffer.length === 0 || flushInFlight) {
      return false;
    }

    const batch = pendingLogsBuffer.splice(0, MAX_PENDING_LOGS);
    const contextSnapshot = contextInfoBuffer.slice(-MAX_CONTEXT_INFO);
    const payload = buildLogsPayload({
      installId: getOrCreateInstallId(),
      appVersion: getAppVersion(),
      logs: batch,
      contextInfo: contextSnapshot,
    });
    const body = JSON.stringify(payload);
    const endpoint = getTelemetryEndpoint();

    if (
      options?.useBeacon &&
      typeof navigator !== 'undefined' &&
      typeof navigator.sendBeacon === 'function'
    ) {
      try {
        const blob = new Blob([body], { type: 'application/json' });
        if (navigator.sendBeacon(endpoint, blob)) {
          return true;
        }
      } catch {
        // Fall through to fetch.
      }
    }

    if (typeof fetch !== 'function') {
      return false;
    }

    flushInFlight = true;
    const controller = typeof AbortController === 'function' ? new AbortController() : null;
    const timeoutId = controller
      ? setTimeout(() => {
          try {
            controller.abort();
          } catch {
            // Ignore abort error.
          }
        }, FLUSH_TIMEOUT_MS)
      : null;

    try {
      const response = await fetch(endpoint, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body,
        keepalive: Boolean(options?.useBeacon),
        signal: controller?.signal,
      });
      return Boolean(response && response.ok);
    } catch {
      return false;
    } finally {
      if (timeoutId !== null) clearTimeout(timeoutId);
      flushInFlight = false;
    }
  } catch {
    flushInFlight = false;
    return false;
  }
}

export function initTelemetry(): void {
  try {
    if (listenersInstalled || typeof window === 'undefined') return;
    listenersInstalled = true;

    window.addEventListener('error', (event: ErrorEvent) => {
      try {
        captureTelemetryError('window.error', event.error || event.message, {
          level: 'error',
          errorCode: event.error?.name || 'WindowError',
          meta: {
            lineno: event.lineno,
            colno: event.colno,
          },
        });
      } catch {
        // Never throw inside error handler.
      }
    });

    window.addEventListener('unhandledrejection', (event: PromiseRejectionEvent) => {
      try {
        captureTelemetryError('window.unhandledrejection', event.reason, {
          level: 'error',
          errorCode: event.reason instanceof Error ? event.reason.name : 'UnhandledRejection',
        });
      } catch {
        // Never throw inside rejection handler.
      }
    });

    window.addEventListener('pagehide', () => {
      void flushTelemetryLogs({ useBeacon: true });
    });
  } catch {
    // Never throw from telemetry init.
  }
}
