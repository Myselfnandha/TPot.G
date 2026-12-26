export type PrewarmConfidence = 'low' | 'medium' | 'high' | 'critical';
export type PrewarmMode = 'off' | 'conservative' | 'balanced' | 'performance' | 'automatic';

const PREWARM_MODE_STORAGE_KEY = 'tg_prewarm_mode';
const DEFAULT_DEBOUNCE_MS = 250;
const DEFAULT_TTL_MS = 30_000;

interface CacheEntry {
  confidence: PrewarmConfidence;
  atMs: number;
}

interface InFlightEntry {
  key: string;
  confidence: PrewarmConfidence;
  controller: AbortController;
}

const RANK: Record<PrewarmConfidence, number> = {
  low: 0,
  medium: 1,
  high: 2,
  critical: 3,
};

let debounceTimer: ReturnType<typeof setTimeout> | null = null;
let pendingKey: string | null = null;
let pendingConfidence: PrewarmConfidence | null = null;
let activeInFlight: InFlightEntry | null = null;
let speculativeSuspended = false;
const recentPrewarms = new Map<string, CacheEntry>();

export function getPrewarmMode(): PrewarmMode {
  if (typeof window === 'undefined') return 'automatic';
  const raw = window.localStorage.getItem(PREWARM_MODE_STORAGE_KEY)?.trim().toLowerCase();
  if (raw === 'off' || raw === 'conservative' || raw === 'balanced' || raw === 'performance' || raw === 'automatic') {
    return raw;
  }
  return 'automatic';
}

export function setPrewarmMode(mode: PrewarmMode): void {
  if (typeof window !== 'undefined') {
    window.localStorage.setItem(PREWARM_MODE_STORAGE_KEY, mode);
  }
  if (mode === 'off') {
    cancelPendingPrewarm();
  }
}

export function setPrewarmSuspended(suspended: boolean): void {
  speculativeSuspended = suspended;
  if (suspended) {
    cancelPendingPrewarm();
  }
}

function isLowBandwidthConnection(): boolean {
  if (typeof navigator === 'undefined') return false;
  const conn = (navigator as Navigator & { connection?: { saveData?: boolean; effectiveType?: string } }).connection;
  if (!conn) return false;
  if (conn.saveData) return true;
  return conn.effectiveType === 'slow-2g' || conn.effectiveType === '2g' || conn.effectiveType === '3g';
}

function resolveEffectivePolicy(
  requested: PrewarmConfidence,
  explicitDebounceMs?: number,
): { tier: PrewarmConfidence; debounceMs: number } | null {
  if (requested === 'critical') {
    return { tier: 'critical', debounceMs: 0 };
  }
  if (requested === 'low') return null;
  if (speculativeSuspended) return null;

  const mode = getPrewarmMode();
  if (mode === 'off') return null;

  const effectiveMode: Exclude<PrewarmMode, 'off' | 'automatic'> =
    mode === 'automatic'
      ? isLowBandwidthConnection()
        ? 'conservative'
        : 'balanced'
      : mode;

  if (effectiveMode === 'conservative') {
    return {
      tier: 'medium',
      debounceMs: explicitDebounceMs ?? 400,
    };
  }
  if (effectiveMode === 'performance') {
    return {
      tier: requested,
      debounceMs: explicitDebounceMs ?? 150,
    };
  }
  // balanced (and automatic on normal bandwidth): medium on focus/details, high only if explicitly requested
  return {
    tier: requested,
    debounceMs: explicitDebounceMs ?? DEFAULT_DEBOUNCE_MS,
  };
}

function mediaKey(chatId: string | number, messageId: number): string {
  return `${String(chatId)}:${Number(messageId)}`;
}

function getAuthHeaders(): Record<string, string> {
  const token =
    typeof window !== 'undefined'
      ? window.localStorage.getItem('tg_power_suite_auth_token') ||
        window.sessionStorage.getItem('tg_power_suite_auth_token') ||
        ''
      : '';
  return token ? { Authorization: `Bearer ${token}` } : {};
}

export function cancelPendingPrewarm(options?: { includeCritical?: boolean }): void {
  if (debounceTimer !== null) {
    clearTimeout(debounceTimer);
    debounceTimer = null;
    pendingKey = null;
    pendingConfidence = null;
  }
  if (activeInFlight) {
    if (activeInFlight.confidence !== 'critical' || options?.includeCritical) {
      activeInFlight.controller.abort();
      activeInFlight = null;
    }
  }
}

export function schedulePrewarm(
  chatId: string | number,
  messageId: number,
  confidence: PrewarmConfidence = 'medium',
  options?: { debounceMs?: number; ttlMs?: number; force?: boolean }
): void {
  if (typeof window === 'undefined' || !messageId) return;
  if (document.hidden && confidence !== 'critical') return;

  const policy = resolveEffectivePolicy(confidence, options?.debounceMs);
  if (!policy) return;
  const effectiveConfidence = policy.tier;
  const debounceMs = policy.debounceMs;

  const key = mediaKey(chatId, messageId);
  const now = Date.now();
  const ttlMs = options?.ttlMs ?? DEFAULT_TTL_MS;

  // Never let a lower-confidence speculative request cancel active critical playback work.
  if (
    activeInFlight &&
    activeInFlight.confidence === 'critical' &&
    effectiveConfidence !== 'critical'
  ) {
    return;
  }

  // Deduplicate against an already in-flight request for the same media at >= confidence.
  if (
    !options?.force &&
    activeInFlight &&
    activeInFlight.key === key &&
    RANK[activeInFlight.confidence] >= RANK[effectiveConfidence]
  ) {
    return;
  }

  // Deduplicate against a recently SUCCEEDED request for the same media at >= confidence.
  const existing = recentPrewarms.get(key);
  if (
    !options?.force &&
    existing &&
    now - existing.atMs < ttlMs &&
    RANK[existing.confidence] >= RANK[effectiveConfidence]
  ) {
    return;
  }

  // If the same key+tier is already debounced, keep its existing timer so rapid focus doesn't starve it.
  if (
    !options?.force &&
    debounceTimer !== null &&
    pendingKey === key &&
    pendingConfidence !== null &&
    RANK[pendingConfidence] >= RANK[effectiveConfidence] &&
    effectiveConfidence !== 'critical'
  ) {
    return;
  }

  // Cancel any obsolete speculative timer/request (or prior critical when escalating to a new critical play).
  cancelPendingPrewarm({ includeCritical: effectiveConfidence === 'critical' });

  const fire = () => {
    debounceTimer = null;
    pendingKey = null;
    pendingConfidence = null;
    const controller = new AbortController();
    const entry: InFlightEntry = { key, confidence: effectiveConfidence, controller };
    activeInFlight = entry;
    const url = `/api/media/prewarm/${encodeURIComponent(String(chatId))}/${encodeURIComponent(String(messageId))}?confidence=${effectiveConfidence}`;
    void fetch(url, {
      method: 'POST',
      headers: getAuthHeaders(),
      credentials: 'same-origin',
      signal: controller.signal,
    })
      .then((resp) => {
        // Only cache confirmed successful preparations so failed/5xx/429 responses remain retryable.
        if (resp.ok) {
          recentPrewarms.set(key, { confidence: effectiveConfidence, atMs: Date.now() });
          if (recentPrewarms.size > 128) {
            const oldest = recentPrewarms.keys().next().value;
            if (oldest) recentPrewarms.delete(oldest);
          }
        }
      })
      .catch(() => {
        // Best-effort speculative preparation; do not cache failures so retries are never suppressed.
      })
      .finally(() => {
        if (activeInFlight === entry) activeInFlight = null;
      });
  };

  if (debounceMs <= 0) {
    fire();
  } else {
    pendingKey = key;
    pendingConfidence = effectiveConfidence;
    debounceTimer = setTimeout(fire, debounceMs);
  }
}

export function clearPrewarmCache(): void {
  cancelPendingPrewarm({ includeCritical: true });
  recentPrewarms.clear();
}
