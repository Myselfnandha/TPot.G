import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  Wifi,
  WifiOff,
  RefreshCw,
  Radio,
  Globe,
  Network,
  Server,
  Send,
  Cpu,
  X,
  Clock,
  CheckCircle2,
  AlertTriangle,
} from 'lucide-react';
import { socketService } from '@/services/socket';
import { api } from '@/services/api';

interface NetworkDiagnostics {
  online: boolean;
  reason?: string | null;
  lan_ip?: string | null;
  backend_ok: boolean;
  telegram_connected: boolean;
  telegram_state?: string | null;
  telegram_reconnect_attempts?: number;
  telegram_last_error?: string | null;
  rust_healthy: boolean;
  rust_url?: string | null;
  active_accounts?: number;
  last_transition_at?: string | null;
  downtime_seconds?: number | null;
  probe_latency_ms?: number | null;
  checked_at?: string | null;
}

type CardTone = 'emerald' | 'amber' | 'rose' | 'neutral';

const DEBOUNCE_SHOW_MS = 2500;
const HEALTHY_POLL_MS = 15000;
const RECOVERED_PILL_MS = 3500;
const FETCH_TIMEOUT_MS = 3500;
const RETRY_BACKOFF_SECONDS = [2, 3, 5, 8] as const;

const formatDuration = (seconds: number): string => {
  const safe = Math.max(0, Math.floor(seconds));
  if (safe < 60) return `${safe}s`;
  const mins = Math.floor(safe / 60);
  const rem = safe % 60;
  if (mins < 60) return `${mins}m ${String(rem).padStart(2, '0')}s`;
  const hrs = Math.floor(mins / 60);
  const remMins = mins % 60;
  return `${hrs}h ${String(remMins).padStart(2, '0')}m`;
};

const getAuthHeaders = (): Record<string, string> => {
  const token = api.getStoredToken();
  const headers: Record<string, string> = { Accept: 'application/json' };
  if (token) {
    headers['Authorization'] = `Bearer ${token}`;
    headers['X-API-Key'] = token;
  }
  return headers;
};

async function fetchJsonWithTimeout<T>(
  url: string,
  options: RequestInit = {},
  timeoutMs = FETCH_TIMEOUT_MS
): Promise<T | null> {
  const controller = new AbortController();
  const timer = window.setTimeout(() => controller.abort(), timeoutMs);
  try {
    const res = await fetch(url, {
      ...options,
      credentials: 'include',
      signal: controller.signal,
      headers: {
        ...getAuthHeaders(),
        ...(options.headers || {}),
      },
    });
    if (!res.ok) return null;
    return (await res.json()) as T;
  } catch {
    return null;
  } finally {
    window.clearTimeout(timer);
  }
}

const toneClasses: Record<
  CardTone,
  { badge: string; dot: string; iconBg: string; icon: string; border: string }
> = {
  emerald: {
    badge:
      'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300 border border-emerald-500/30',
    dot: 'bg-emerald-500',
    iconBg: 'bg-emerald-500/15',
    icon: 'text-emerald-600 dark:text-emerald-400',
    border: 'border-border',
  },
  amber: {
    badge: 'bg-amber-500/15 text-amber-700 dark:text-amber-300 border border-amber-500/30',
    dot: 'bg-amber-500',
    iconBg: 'bg-amber-500/15',
    icon: 'text-amber-600 dark:text-amber-400',
    border: 'border-amber-500/35',
  },
  rose: {
    badge: 'bg-rose-500/15 text-rose-700 dark:text-rose-300 border border-rose-500/30',
    dot: 'bg-rose-500',
    iconBg: 'bg-rose-500/15',
    icon: 'text-rose-600 dark:text-rose-400',
    border: 'border-rose-500/35',
  },
  neutral: {
    badge: 'bg-muted text-muted-foreground border border-border',
    dot: 'bg-muted-foreground/60',
    iconBg: 'bg-muted',
    icon: 'text-muted-foreground',
    border: 'border-border',
  },
};

interface DiagnosticCardProps {
  icon: React.ReactNode;
  label: string;
  statusText: string;
  tone: CardTone;
  detail?: string;
  subDetail?: string;
  monoDetail?: boolean;
}

const DiagnosticCard: React.FC<DiagnosticCardProps> = ({
  icon,
  label,
  statusText,
  tone,
  detail,
  subDetail,
  monoDetail = false,
}) => {
  const style = toneClasses[tone];
  return (
    <div
      className={`rounded-xl border ${style.border} bg-background/60 p-3.5 flex flex-col gap-2 transition-colors`}
    >
      <div className="flex items-center justify-between gap-2">
        <div className="flex items-center gap-2 min-w-0">
          <div className={`p-1.5 rounded-lg shrink-0 ${style.iconBg} ${style.icon}`}>{icon}</div>
          <span className="text-xs font-medium text-muted-foreground truncate">{label}</span>
        </div>
        <span
          className={`inline-flex items-center gap-1.5 px-2 py-0.5 rounded-full text-[10px] font-semibold uppercase tracking-wide shrink-0 ${style.badge}`}
        >
          <span className={`h-1.5 w-1.5 rounded-full ${style.dot}`} />
          {statusText}
        </span>
      </div>
      {(detail || subDetail) && (
        <div className="space-y-0.5 min-w-0">
          {detail && (
            <div
              className={`text-xs font-medium text-foreground truncate ${monoDetail ? 'font-mono' : ''}`}
              title={detail}
            >
              {detail}
            </div>
          )}
          {subDetail && (
            <div className="text-[11px] text-muted-foreground truncate" title={subDetail}>
              {subDetail}
            </div>
          )}
        </div>
      )}
    </div>
  );
};

export const NetworkWatchdogBanner: React.FC = () => {
  const [browserOnline, setBrowserOnline] = useState<boolean>(
    typeof navigator !== 'undefined' ? navigator.onLine !== false : true
  );
  const [isSocketConnected, setIsSocketConnected] = useState<boolean>(socketService.isConnected);
  const [diagnostics, setDiagnostics] = useState<NetworkDiagnostics | null>(null);
  const [backendReachable, setBackendReachable] = useState<boolean>(true);
  const [isOnline, setIsOnline] = useState<boolean>(
    typeof navigator !== 'undefined' ? navigator.onLine !== false : true
  );
  const [lastSocketReason, setLastSocketReason] = useState<string>('');
  const [lastLanIp, setLastLanIp] = useState<string>('');

  const [showOverlay, setShowOverlay] = useState<boolean>(false);
  const [isDismissed, setIsDismissed] = useState<boolean>(false);
  const [isReconnecting, setIsReconnecting] = useState<boolean>(false);
  const [justReconnected, setJustReconnected] = useState<boolean>(false);
  const [downtimeSeconds, setDowntimeSeconds] = useState<number>(0);
  const [retryCountdown, setRetryCountdown] = useState<number>(RETRY_BACKOFF_SECONDS[0]);

  const mountedRef = useRef<boolean>(true);
  const inFlightRef = useRef<boolean>(false);
  const backoffIdxRef = useRef<number>(0);
  const disconnectedSinceRef = useRef<number | null>(null);
  const debounceTimerRef = useRef<number | null>(null);
  const recoveredTimerRef = useRef<number | null>(null);
  const wasDegradedRef = useRef<boolean>(false);

  const hasNetworkIssue = useMemo(() => {
    const telegramDisconnected = diagnostics !== null && !diagnostics.telegram_connected;
    const socketStuckOffline = !isSocketConnected && !browserOnline;
    return !browserOnline || !isOnline || !backendReachable || telegramDisconnected || socketStuckOffline;
  }, [browserOnline, isOnline, backendReachable, diagnostics, isSocketConnected]);

  const isFullyHealthy = useMemo(() => {
    return (
      browserOnline &&
      isOnline &&
      backendReachable &&
      (diagnostics === null || diagnostics.telegram_connected)
    );
  }, [browserOnline, isOnline, backendReachable, diagnostics]);

  const applyDiagnostics = useCallback((data: NetworkDiagnostics | null) => {
    if (!mountedRef.current) return;
    if (data) {
      setDiagnostics(data);
      setBackendReachable(data.backend_ok !== false);
      setIsOnline(Boolean(data.online));
      if (data.lan_ip) setLastLanIp(data.lan_ip);
      if (data.reason) setLastSocketReason(data.reason);
    } else {
      setBackendReachable(false);
    }
  }, []);

  const refreshDiagnostics = useCallback(async () => {
    const data = await fetchJsonWithTimeout<NetworkDiagnostics>('/api/system/network/diagnostics', {
      method: 'GET',
    });
    if (data) {
      applyDiagnostics(data);
      return data;
    }
    // Fallback probe if diagnostics endpoint isn't reachable
    try {
      const status = await api.getAuthStatus();
      if (!mountedRef.current) return null;
      if (status) {
        setBackendReachable(true);
        setIsOnline(navigator.onLine !== false);
        setDiagnostics((prev) =>
          prev
            ? { ...prev, backend_ok: true, online: navigator.onLine !== false }
            : {
                online: navigator.onLine !== false,
                backend_ok: true,
                telegram_connected: Boolean(status.authenticated),
                telegram_state: status.authenticated ? 'connected' : 'disconnected',
                rust_healthy: false,
              }
        );
        return null;
      }
    } catch {
      if (!mountedRef.current) return null;
      setBackendReachable(false);
      if (!navigator.onLine) {
        setIsOnline(false);
      }
    }
    return null;
  }, [applyDiagnostics]);

  const attemptReconnect = useCallback(
    async (isManual: boolean) => {
      if (inFlightRef.current) return;
      inFlightRef.current = true;
      setIsReconnecting(true);
      if (isManual) {
        backoffIdxRef.current = 0;
      }

      try {
        const res = await fetchJsonWithTimeout<NetworkDiagnostics>(
          '/api/system/network/reconnect',
          { method: 'POST' },
          6000
        );

        if (res) {
          applyDiagnostics(res);
          if (!socketService.isConnected) {
            socketService.reconnectWithToken();
          } else {
            socketService.requestQueueSnapshot();
          }
          if (res.online && res.telegram_connected && res.backend_ok !== false) {
            backoffIdxRef.current = 0;
          }
        } else {
          // Fallback when backend is unreachable or endpoint unavailable
          try {
            const status = await api.getAuthStatus();
            if (status && mountedRef.current) {
              setBackendReachable(true);
              setIsOnline(navigator.onLine !== false);
              socketService.reconnectWithToken();
              await refreshDiagnostics();
            }
          } catch {
            if (mountedRef.current) {
              setBackendReachable(false);
              if (!navigator.onLine) setIsOnline(false);
            }
          }
        }
      } finally {
        inFlightRef.current = false;
        if (mountedRef.current) {
          setIsReconnecting(false);
          const nextIdx = isManual
            ? 0
            : Math.min(backoffIdxRef.current + 1, RETRY_BACKOFF_SECONDS.length - 1);
          backoffIdxRef.current = nextIdx;
          setRetryCountdown(RETRY_BACKOFF_SECONDS[nextIdx]);
        }
      }
    },
    [applyDiagnostics, refreshDiagnostics]
  );

  // Manage debounce show / instant auto-hide / green reconnected pill
  useEffect(() => {
    if (hasNetworkIssue) {
      if (disconnectedSinceRef.current === null) {
        disconnectedSinceRef.current = Date.now();
      }
      if (!wasDegradedRef.current) {
        wasDegradedRef.current = true;
        backoffIdxRef.current = 0;
        setRetryCountdown(RETRY_BACKOFF_SECONDS[0]);
      }
      if (recoveredTimerRef.current !== null) {
        window.clearTimeout(recoveredTimerRef.current);
        recoveredTimerRef.current = null;
      }
      setJustReconnected(false);

      if (!showOverlay && debounceTimerRef.current === null) {
        debounceTimerRef.current = window.setTimeout(() => {
          debounceTimerRef.current = null;
          if (mountedRef.current) {
            setShowOverlay(true);
          }
        }, DEBOUNCE_SHOW_MS);
      }
    } else if (isFullyHealthy) {
      if (debounceTimerRef.current !== null) {
        window.clearTimeout(debounceTimerRef.current);
        debounceTimerRef.current = null;
      }
      const hadVisibleRecovery = wasDegradedRef.current || showOverlay;
      wasDegradedRef.current = false;
      disconnectedSinceRef.current = null;
      backoffIdxRef.current = 0;
      setDowntimeSeconds(0);
      setShowOverlay(false);
      setIsDismissed(false);

      if (hadVisibleRecovery) {
        setJustReconnected(true);
        if (recoveredTimerRef.current !== null) {
          window.clearTimeout(recoveredTimerRef.current);
        }
        recoveredTimerRef.current = window.setTimeout(() => {
          recoveredTimerRef.current = null;
          if (mountedRef.current) setJustReconnected(false);
        }, RECOVERED_PILL_MS);
      }
    }
  }, [hasNetworkIssue, isFullyHealthy, showOverlay]);

  // Downtime ticker + auto-retry countdown while degraded
  useEffect(() => {
    if (!hasNetworkIssue) return;
    const interval = window.setInterval(() => {
      if (disconnectedSinceRef.current !== null) {
        const localElapsed = Math.floor((Date.now() - disconnectedSinceRef.current) / 1000);
        const serverElapsed =
          typeof diagnostics?.downtime_seconds === 'number'
            ? Math.floor(diagnostics.downtime_seconds)
            : 0;
        setDowntimeSeconds(Math.max(localElapsed, serverElapsed));
      }
      if (!inFlightRef.current) {
        setRetryCountdown((prev) => {
          if (prev <= 1) {
            void attemptReconnect(false);
            return RETRY_BACKOFF_SECONDS[backoffIdxRef.current];
          }
          return prev - 1;
        });
      }
    }, 1000);
    return () => window.clearInterval(interval);
  }, [hasNetworkIssue, diagnostics?.downtime_seconds, attemptReconnect]);

  // Subscriptions + initial diagnostic probe + gentle healthy poll
  useEffect(() => {
    mountedRef.current = true;

    const handleBrowserOnline = () => {
      setBrowserOnline(true);
      setIsOnline(true);
      backoffIdxRef.current = 0;
      void attemptReconnect(false);
    };

    const handleBrowserOffline = () => {
      setBrowserOnline(false);
      setIsOnline(false);
      setLastSocketReason('browser_offline');
    };

    window.addEventListener('online', handleBrowserOnline);
    window.addEventListener('offline', handleBrowserOffline);

    const unsubNetwork = socketService.onNetworkStatus((data) => {
      setIsOnline(Boolean(data.online));
      if (data.reason) setLastSocketReason(data.reason);
      if (data.ip) setLastLanIp(data.ip);
      if (data.online) {
        socketService.requestQueueSnapshot();
        void refreshDiagnostics();
      }
    });

    const unsubSocket = socketService.onConnectionChange((connected) => {
      setIsSocketConnected(connected);
      if (connected) {
        void refreshDiagnostics();
      }
    });

    const initialTimer = window.setTimeout(() => {
      if (mountedRef.current) void refreshDiagnostics();
    }, 450);

    const pollInterval = window.setInterval(() => {
      if (document.visibilityState === 'visible' && !inFlightRef.current) {
        void refreshDiagnostics();
      }
    }, HEALTHY_POLL_MS);

    return () => {
      mountedRef.current = false;
      window.removeEventListener('online', handleBrowserOnline);
      window.removeEventListener('offline', handleBrowserOffline);
      unsubNetwork();
      unsubSocket();
      window.clearTimeout(initialTimer);
      window.clearInterval(pollInterval);
      if (debounceTimerRef.current !== null) {
        window.clearTimeout(debounceTimerRef.current);
        debounceTimerRef.current = null;
      }
      if (recoveredTimerRef.current !== null) {
        window.clearTimeout(recoveredTimerRef.current);
        recoveredTimerRef.current = null;
      }
    };
  }, [attemptReconnect, refreshDiagnostics]);

  // Brief green recovered pill
  if (justReconnected && !showOverlay) {
    return (
      <div className="fixed top-4 left-1/2 -translate-x-1/2 z-[100] pointer-events-none px-4">
        <div className="pointer-events-auto flex items-center gap-2.5 rounded-full border border-emerald-500/40 bg-card/95 px-4 py-2 shadow-xl backdrop-blur-md animate-in fade-in slide-in-from-top-2 duration-300">
          <div className="flex h-6 w-6 items-center justify-center rounded-full bg-emerald-500/20 text-emerald-600 dark:text-emerald-400">
            <CheckCircle2 className="h-4 w-4" />
          </div>
          <span className="text-xs font-semibold text-foreground">Network Reconnected</span>
          {(diagnostics?.lan_ip || lastLanIp) && (
            <span className="hidden sm:inline font-mono text-[11px] text-muted-foreground">
              LAN {diagnostics?.lan_ip || lastLanIp}
            </span>
          )}
          {typeof diagnostics?.probe_latency_ms === 'number' && (
            <span className="rounded-full bg-emerald-500/15 px-2 py-0.5 text-[10px] font-semibold text-emerald-700 dark:text-emerald-300">
              {Math.round(diagnostics.probe_latency_ms)} ms
            </span>
          )}
        </div>
      </div>
    );
  }

  if (!showOverlay) {
    return null;
  }

  // Non-blocking compact pill when user dismissed the overlay while still offline/recovering
  if (isDismissed) {
    return (
      <div className="fixed bottom-4 right-4 z-[100]">
        <div className="flex items-center gap-2.5 rounded-full border border-rose-500/40 bg-card/95 px-3.5 py-2 shadow-xl backdrop-blur-md">
          <span className="relative flex h-2.5 w-2.5 shrink-0">
            <span className="animate-ping absolute inline-flex h-full w-full rounded-full bg-rose-400 opacity-75" />
            <span className="relative inline-flex rounded-full h-2.5 w-2.5 bg-rose-500" />
          </span>
          <span className="text-xs font-medium text-foreground">
            {!isOnline || !browserOnline ? 'Offline' : 'Reconnecting'} · {formatDuration(downtimeSeconds)}
          </span>
          <button
            type="button"
            onClick={() => setIsDismissed(false)}
            className="rounded-full border border-border bg-background px-2.5 py-0.5 text-[11px] font-medium text-foreground hover:bg-muted transition-colors cursor-pointer"
          >
            Details
          </button>
          <button
            type="button"
            onClick={() => void attemptReconnect(true)}
            disabled={isReconnecting}
            className="rounded-full p-1 text-muted-foreground hover:text-foreground hover:bg-muted transition-colors disabled:opacity-50 cursor-pointer"
            title="Reconnect Now"
          >
            <RefreshCw className={`h-3.5 w-3.5 ${isReconnecting ? 'animate-spin' : ''}`} />
          </button>
        </div>
      </div>
    );
  }

  const internetOnline = browserOnline && isOnline;
  const effectiveLanIp = diagnostics?.lan_ip || lastLanIp || '';
  const latencyMs =
    typeof diagnostics?.probe_latency_ms === 'number'
      ? `${Math.round(diagnostics.probe_latency_ms)} ms`
      : undefined;
  const internetReason =
    diagnostics?.reason || lastSocketReason || (browserOnline ? undefined : 'Browser offline');

  const telegramConnected = diagnostics ? Boolean(diagnostics.telegram_connected) : false;
  const telegramState = diagnostics?.telegram_state?.toLowerCase() || '';
  const telegramReconnecting =
    !telegramConnected &&
    (telegramState.includes('reconnect') ||
      telegramState.includes('connect') ||
      (diagnostics?.telegram_reconnect_attempts ?? 0) > 0);

  const telegramTone: CardTone =
    diagnostics === null
      ? backendReachable
        ? 'neutral'
        : 'rose'
      : telegramConnected
        ? 'emerald'
        : telegramReconnecting
          ? 'amber'
          : 'rose';

  const telegramStatusLabel =
    diagnostics === null
      ? 'Unknown'
      : telegramConnected
        ? 'Connected'
        : telegramReconnecting
          ? 'Reconnecting'
          : 'Disconnected';

  const socketTone: CardTone = isSocketConnected ? 'emerald' : internetOnline ? 'amber' : 'rose';
  const socketStatusLabel = isSocketConnected
    ? 'Connected'
    : internetOnline
      ? 'Syncing'
      : 'Disconnected';

  const rustHealthy = Boolean(diagnostics?.rust_healthy);
  const rustTone: CardTone =
    diagnostics === null ? 'neutral' : rustHealthy ? 'emerald' : 'amber';
  const rustStatusLabel = diagnostics === null ? 'Unknown' : rustHealthy ? 'Healthy' : 'Unavailable';

  const headline = !internetOnline
    ? 'Network Disconnected'
    : !backendReachable
      ? 'Backend API Unreachable'
      : 'Telegram Connection Lost';

  const subHeadline = !internetOnline
    ? 'Your connection dropped. Waiting for internet carrier to restore and resuming transfers automatically.'
    : !backendReachable
      ? 'Unable to reach the local backend service. Retrying automatically while keeping your cached UI intact.'
      : 'Internet is online, but the Telegram MTProto session is currently recovering.';

  return (
    <div
      className="fixed inset-0 z-[100] flex items-center justify-center bg-background/80 backdrop-blur-md p-4 animate-in fade-in duration-200"
      role="dialog"
      aria-modal="true"
      aria-labelledby="network-watchdog-title"
    >
      <div className="w-full max-w-2xl rounded-2xl border border-border bg-card shadow-2xl overflow-hidden">
        {/* Header */}
        <div className="flex items-start justify-between gap-4 border-b border-border px-5 py-4 sm:px-6 sm:py-5">
          <div className="flex items-start gap-3.5 min-w-0">
            <div className="relative flex h-11 w-11 shrink-0 items-center justify-center rounded-xl bg-rose-500/15 text-rose-600 dark:text-rose-400">
              {!internetOnline ? (
                <WifiOff className="h-5 w-5" />
              ) : (
                <AlertTriangle className="h-5 w-5" />
              )}
              <span className="absolute -top-0.5 -right-0.5 flex h-3 w-3">
                <span className="animate-ping absolute inline-flex h-full w-full rounded-full bg-rose-400 opacity-75" />
                <span className="relative inline-flex rounded-full h-3 w-3 bg-rose-500" />
              </span>
            </div>
            <div className="min-w-0 space-y-1">
              <div className="flex flex-wrap items-center gap-2">
                <h2
                  id="network-watchdog-title"
                  className="text-base sm:text-lg font-semibold text-foreground leading-tight"
                >
                  {headline}
                </h2>
                <span className="inline-flex items-center gap-1 rounded-full bg-rose-500/15 border border-rose-500/30 px-2 py-0.5 text-[10px] font-bold uppercase tracking-wider text-rose-700 dark:text-rose-300">
                  <Clock className="h-3 w-3" />
                  Offline for {formatDuration(downtimeSeconds)}
                </span>
              </div>
              <p className="text-xs sm:text-sm text-muted-foreground leading-relaxed">
                {subHeadline}
              </p>
            </div>
          </div>

          <button
            type="button"
            onClick={() => setIsDismissed(true)}
            className="rounded-lg p-1.5 text-muted-foreground hover:text-foreground hover:bg-muted transition-colors shrink-0 cursor-pointer"
            aria-label="Dismiss network overlay"
            title="Dismiss and inspect cached UI"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        {/* Live Diagnostic Cards */}
        <div className="p-5 sm:p-6">
          <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 gap-3">
            <DiagnosticCard
              icon={internetOnline ? <Globe className="h-4 w-4" /> : <WifiOff className="h-4 w-4" />}
              label="Internet / Carrier"
              statusText={internetOnline ? 'Online' : 'Offline'}
              tone={internetOnline ? 'emerald' : 'rose'}
              detail={latencyMs ? `Latency: ${latencyMs}` : internetOnline ? 'Reachable' : 'No carrier'}
              subDetail={internetReason}
            />

            <DiagnosticCard
              icon={<Network className="h-4 w-4" />}
              label="LAN IP"
              statusText={effectiveLanIp ? 'Assigned' : 'None'}
              tone={effectiveLanIp ? 'emerald' : 'neutral'}
              detail={effectiveLanIp || 'Unavailable'}
              subDetail={effectiveLanIp ? 'Local interface' : 'Waiting for DHCP'}
              monoDetail
            />

            <DiagnosticCard
              icon={<Server className="h-4 w-4" />}
              label="Backend API"
              statusText={backendReachable ? 'Reachable' : 'Unreachable'}
              tone={backendReachable ? 'emerald' : 'rose'}
              detail={backendReachable ? 'Responding normally' : 'Connection refused / timeout'}
              subDetail={
                diagnostics?.checked_at
                  ? `Checked ${new Date(diagnostics.checked_at).toLocaleTimeString()}`
                  : undefined
              }
            />

            <DiagnosticCard
              icon={<Radio className="h-4 w-4" />}
              label="Realtime Socket"
              statusText={socketStatusLabel}
              tone={socketTone}
              detail={
                isSocketConnected
                  ? 'Live telemetry active'
                  : internetOnline
                    ? 'Attempting handshake...'
                    : 'Waiting for network'
              }
              subDetail="Socket.IO transport"
            />

            <DiagnosticCard
              icon={<Send className="h-4 w-4" />}
              label="Telegram MTProto"
              statusText={telegramStatusLabel}
              tone={telegramTone}
              detail={
                diagnostics?.telegram_reconnect_attempts
                  ? `Attempts: ${diagnostics.telegram_reconnect_attempts}`
                  : telegramConnected
                    ? 'Session active'
                    : diagnostics?.telegram_state || 'Waiting to reconnect'
              }
              subDetail={diagnostics?.telegram_last_error || undefined}
            />

            <DiagnosticCard
              icon={<Cpu className="h-4 w-4" />}
              label="Rust Core"
              statusText={rustStatusLabel}
              tone={rustTone}
              detail={
                diagnostics !== null
                  ? `Active accounts: ${diagnostics.active_accounts ?? 0}`
                  : 'Awaiting diagnostics'
              }
              subDetail={diagnostics?.rust_url || undefined}
            />
          </div>
        </div>

        {/* Footer Controls */}
        <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3 border-t border-border bg-muted/30 px-5 py-3.5 sm:px-6">
          <div className="flex items-center gap-2 text-xs text-muted-foreground">
            {isReconnecting ? (
              <>
                <RefreshCw className="h-3.5 w-3.5 animate-spin text-foreground" />
                <span>Checking connection and running recovery...</span>
              </>
            ) : (
              <>
                <Wifi className="h-3.5 w-3.5" />
                <span>
                  Retrying in <span className="font-semibold text-foreground">{retryCountdown}s</span>...
                </span>
              </>
            )}
          </div>

          <div className="flex items-center justify-end gap-2">
            <button
              type="button"
              onClick={() => setIsDismissed(true)}
              className="rounded-lg border border-border bg-background px-3.5 py-2 text-xs font-medium text-foreground hover:bg-muted transition-colors cursor-pointer"
            >
              Dismiss
            </button>
            <button
              type="button"
              onClick={() => void attemptReconnect(true)}
              disabled={isReconnecting}
              className="inline-flex items-center gap-2 rounded-lg bg-primary px-4 py-2 text-xs font-semibold text-primary-foreground hover:bg-primary/90 transition-colors shadow-sm disabled:opacity-60 cursor-pointer"
            >
              <RefreshCw className={`h-3.5 w-3.5 ${isReconnecting ? 'animate-spin' : ''}`} />
              <span>{isReconnecting ? 'Reconnecting...' : 'Reconnect Now'}</span>
            </button>
          </div>
        </div>
      </div>
    </div>
  );
};
