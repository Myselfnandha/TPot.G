import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useApp } from '@/context/AppContext';
import type {
  ChatItem,
  CinemaVideo,
  ContinueWatchingItem,
  DiscoveryBotDialog,
  DiscoveryRuleStatus,
  SeriesTrackerStatus,
  TrackedEpisodeRelease,
  TrackedEpisodeVariant,
  TrackedSeriesRule,
} from '@/types';
import { api, type ShowMetadataResult } from '@/services/api';
import { socketService } from '@/services/socket';
import { readStorage } from '@/lib/clipboard';
import { formatBytes } from '@/lib/formatters';
import { formatMediaDate } from '@/lib/seriesDraftEngine';
import { ChatPickerModal } from '@/components/ChatPickerModal';
import { VideoPlayerModal } from '@/components/VideoPlayerModal';
import {
  CinemaMediaCard,
  MediaCardGrid,
  MediaCollectionListItem,
  MediaSplitPane,
} from '@/components/media';
import { Button } from '@/components/ui/button';
import { Checkbox } from '@/components/ui/checkbox';
import { Input } from '@/components/ui/input';
import { Badge } from '@/components/ui/badge';
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu';
import {
  AlertCircle,
  Ban,
  Bell,
  Bookmark,
  Bot,
  Calendar,
  Check,
  CheckCheck,
  ChevronDown,
  ChevronUp,
  Download,
  ExternalLink,
  Loader2,
  MoreVertical,
  Pause,
  Pencil,
  Play,
  Plus,
  RefreshCw,
  RotateCcw,
  Search,
  ShieldCheck,
  Sparkles,
  Trash2,
  Tv,
  Undo2,
  X,
} from 'lucide-react';

/** Extended rule type carrying optional web metadata & ended_seasons fields from backend. */
type ExtendedSeriesRule = TrackedSeriesRule & {
  ended_seasons?: number[];
  poster_url?: string | null;
  overview?: string | null;
  web_status?: string | null;
  web_seasons?: number | null;
  web_latest_season?: number | null;
  web_latest_episode?: number | null;
  language?: string | null;
  genres?: string[];
};

interface SeriesWatchlistPanelProps {
  compact?: boolean;
  onPlayVideo?: (video: CinemaVideo) => void;
  snifferHeaderSlot?: React.ReactNode;
  snifferDrawerSlot?: React.ReactNode;
}

const QUALITY_TARGET_OPTIONS = [
  { value: 0, label: 'Auto Best (4K > 1080p > 720p)' },
  { value: 2160, label: '4K / 2160p Target' },
  { value: 1080, label: '1080p Full HD Target' },
  { value: 720, label: '720p HD Target' },
];

const MIN_QUALITY_OPTIONS = [
  { value: 0, label: 'Any Quality' },
  { value: 720, label: '720p+' },
  { value: 1080, label: '1080p+' },
  { value: 2160, label: '4K Only' },
];

function formatCutoffBadge(season: number, episode: number): string {
  return `S${String(Math.max(0, season)).padStart(2, '0')}E${String(Math.max(0, episode)).padStart(2, '0')}`;
}

function formatNextPreview(seasonStr: string, epStr: string): string {
  const s = Math.max(0, Number(seasonStr) || 0);
  const e = Math.max(0, Number(epStr) || 0);
  if (s === 0 && e === 0) return 'Fetches all episodes from S01E01+';
  const nextS = Math.max(1, s);
  const nextEp = e + 1;
  return `Fetches S${String(nextS).padStart(2, '0')}E${String(nextEp).padStart(2, '0')}+ and S${String(nextS + 1).padStart(2, '0')}+`;
}

function formatTimeAgo(epochSec?: number): string {
  if (!epochSec) return '';
  const diff = Math.max(0, Math.floor(Date.now() / 1000 - epochSec));
  if (diff < 60) return `${diff}s ago`;
  if (diff < 3600) return `${Math.floor(diff / 60)}m ago`;
  return `${Math.floor(diff / 3600)}h ago`;
}

function getSeriesInitials(title: string): string {
  const words = title.trim().split(/\s+/).filter(Boolean);
  if (words.length === 0) return 'TV';
  if (words.length === 1) return words[0].slice(0, 2).toUpperCase();
  return `${words[0][0] || ''}${words[1][0] || ''}`.toUpperCase();
}

function getDetectionThumbUrl(det: TrackedEpisodeRelease): string {
  return `/stream/${encodeURIComponent(String(det.chat_id))}/${det.message_id}/thumb`;
}

function formatSnifferEpisodePill(det: TrackedEpisodeRelease): string | null {
  if (det.episode_start && det.episode_start > 0) {
    const start = String(det.episode_start).padStart(2, '0');
    if (det.episode_end && det.episode_end > det.episode_start) {
      return `EP${start}-${String(det.episode_end).padStart(2, '0')}`;
    }
    return `EP${start}`;
  }
  if (det.episode_label) {
    const match = det.episode_label.match(/(?:EP|E)(\d+)(?:\s*[-–]\s*(?:EP|E)?(\d+))?/i);
    if (match) {
      const start = String(Number(match[1])).padStart(2, '0');
      if (match[2] && Number(match[2]) > Number(match[1])) {
        return `EP${start}-${String(Number(match[2])).padStart(2, '0')}`;
      }
      return `EP${start}`;
    }
    if (det.season && det.season > 0) {
      return det.episode_label;
    }
  }
  return null;
}

function isEndedStatus(status?: string | null): boolean {
  if (!status) return false;
  return /end|cancel|finish|complete/i.test(status);
}

function extractYear(premiered?: string | null): string {
  if (!premiered) return '';
  const m = String(premiered).match(/\d{4}/);
  return m ? m[0] : '';
}

function getWebStatusBadgeClass(status?: string | null): string {
  if (!status) return 'border-border/60 text-muted-foreground';
  if (/run|air|return|ongo/i.test(status)) {
    return 'border-emerald-500/35 bg-emerald-500/10 text-emerald-700 dark:text-emerald-400';
  }
  if (isEndedStatus(status)) {
    return 'border-rose-500/35 bg-rose-500/10 text-rose-700 dark:text-rose-400';
  }
  return 'border-sky-500/35 bg-sky-500/10 text-sky-700 dark:text-sky-400';
}

function getShortQualityLabel(qualityLabel?: string | null, qualityScore?: number): string {
  const raw = (qualityLabel || '').trim();
  if (/2160|4k|uhd/i.test(raw)) return '4K';
  if (/1080/i.test(raw)) return '1080p';
  if (/720/i.test(raw)) return '720p';
  if (/480/i.test(raw)) return '480p';
  if (/360/i.test(raw)) return '360p';
  if (qualityScore && qualityScore >= 2160) return '4K';
  if (qualityScore && qualityScore >= 1080) return '1080p';
  if (qualityScore && qualityScore >= 720) return '720p';
  if (qualityScore && qualityScore >= 480) return '480p';
  return raw.split(/\s+/)[0] || 'HD';
}

function getEpisodeSlotKey(showId: string, ep: TrackedEpisodeRelease): string {
  return ep.episode_start && ep.episode_start > 0
    ? `${showId}_S${ep.season}_E${ep.episode_start}-${ep.episode_end || ep.episode_start}`
    : ep.id;
}

function buildEpisodeVariants(episodes: TrackedEpisodeRelease[]): TrackedEpisodeVariant[] {
  const byMsgKey = new Map<string, TrackedEpisodeVariant>();
  const add = (v: TrackedEpisodeVariant) => {
    const key = `${String(v.chat_id)}_${v.message_id}`;
    const existing = byMsgKey.get(key);
    if (
      !existing ||
      (v.quality_score || 0) > (existing.quality_score || 0) ||
      ((v.quality_score || 0) === (existing.quality_score || 0) &&
        (v.file_size || 0) > (existing.file_size || 0))
    ) {
      byMsgKey.set(key, v);
    }
  };
  for (const ep of episodes) {
    if (Array.isArray(ep.variants)) {
      for (const v of ep.variants) {
        if (v && v.id) add(v);
      }
    }
    const canonicalKey = `${String(ep.chat_id)}_${ep.message_id}`;
    if (!byMsgKey.has(canonicalKey)) {
      add({
        id: ep.id,
        detection_id: ep.id,
        rule_id: ep.rule_id,
        chat_id: ep.chat_id,
        chat_title: ep.chat_title,
        message_id: ep.message_id,
        filename: ep.filename,
        clean_name: ep.clean_name,
        file_size: ep.file_size,
        resolution: ep.resolution,
        quality_label: ep.quality_label,
        quality_score: ep.quality_score,
        posted_at: ep.posted_at,
        detected_at: ep.detected_at,
        updated_at: ep.updated_at,
        stream_url: ep.stream_url,
        download_url: ep.download_url,
      });
    }
  }
  return Array.from(byMsgKey.values()).sort(
    (a, b) =>
      (b.quality_score || 0) - (a.quality_score || 0) ||
      (b.resolution || 0) - (a.resolution || 0) ||
      (b.file_size || 0) - (a.file_size || 0)
  );
}

function findActiveVariant(
  canonicalDet: TrackedEpisodeRelease,
  sortedVariants: TrackedEpisodeVariant[],
  selectedId?: string
): TrackedEpisodeVariant {
  return (
    (selectedId ? sortedVariants.find((v) => v.id === selectedId) : undefined) ||
    sortedVariants.find(
      (v) =>
        String(v.chat_id) === String(canonicalDet.chat_id) &&
        v.message_id === canonicalDet.message_id
    ) ||
    sortedVariants[0]
  );
}

function applyVariantToDetection(
  canonicalDet: TrackedEpisodeRelease,
  variant: TrackedEpisodeVariant
): TrackedEpisodeRelease {
  return {
    ...canonicalDet,
    chat_id: variant.chat_id,
    chat_title: variant.chat_title,
    message_id: variant.message_id,
    filename: variant.filename,
    clean_name: variant.clean_name,
    file_size: variant.file_size,
    resolution: variant.resolution,
    quality_label: variant.quality_label,
    quality_score: variant.quality_score,
    posted_at: variant.posted_at,
    stream_url: variant.stream_url,
    download_url: variant.download_url,
  };
}

export const SeriesWatchlistPanel: React.FC<SeriesWatchlistPanelProps> = ({
  compact = false,
  onPlayVideo,
  snifferHeaderSlot,
  snifferDrawerSlot,
}) => {
  const { addToast } = useApp();
  const [rules, setRules] = useState<ExtendedSeriesRule[]>([]);
  const [detections, setDetections] = useState<TrackedEpisodeRelease[]>([]);
  const [status, setStatus] = useState<SeriesTrackerStatus | null>(null);
  const [loading, setLoading] = useState(false);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [scanning, setScanning] = useState(false);

  // User-selected quality variant detection ID per episode slot key
  const [selectedVariantBySlot, setSelectedVariantBySlot] = useState<Record<string, string>>({});

  // Add vs Edit form state (Add renders at top; Edit renders inline under selected show header)
  const [showAddForm, setShowAddForm] = useState(false);
  const [editingRuleId, setEditingRuleId] = useState<string | null>(null);

  const [showCompactRules, setShowCompactRules] = useState(false);
  const [showAllCompactDetections, setShowAllCompactDetections] = useState(false);
  const [selectedRuleFilter, setSelectedRuleFilter] = useState<string | null>(null);
  const [selectedShowId, setSelectedShowId] = useState<string | null>(null);
  const [activeSeasons, setActiveSeasons] = useState<Record<string, number>>({});
  const [isChannelPickerOpen, setChannelPickerOpen] = useState(false);
  const [previewVideo, setPreviewVideo] = useState<CinemaVideo | null>(null);
  const [busyActionId, setBusyActionId] = useState<string | null>(null);
  const [confirmDeleteRuleId, setConfirmDeleteRuleId] = useState<string | null>(null);
  const [autoPlaylistLaunching, setAutoPlaylistLaunching] = useState(false);
  const [continueWatching, setContinueWatching] = useState<ContinueWatchingItem[]>([]);
  const [activeStreamSet, setActiveStreamSet] = useState<Set<string>>(() => new Set());
  const [defaultPlayerPref, setDefaultPlayerPref] = useState<'vlc' | 'web'>(() =>
    readStorage('tg_player_pref', 'vlc') === 'web' ? 'web' : 'vlc'
  );
  const [lastScanNotice, setLastScanNotice] = useState<{
    scannedChats?: number;
    globalHits?: number;
    matched?: number;
    timestamp: number;
    reason?: string | null;
    cooldownRemaining?: number;
    error?: string | null;
  } | null>(null);

  // Discovery / Search Bots config (shown ONLY when adding or editing a tracked show)
  const [showDiscoveryConfig, setShowDiscoveryConfig] = useState(false);
  const [discoveryBots, setDiscoveryBots] = useState<DiscoveryBotDialog[]>([]);
  const [selectedBotIds, setSelectedBotIds] = useState<string[]>([]);
  const [staleDays, setStaleDays] = useState<number>(5);
  const [publicOnly, setPublicOnly] = useState<boolean>(false);
  const [discoveryLoadingBots, setDiscoveryLoadingBots] = useState(false);
  const [discoverySaving, setDiscoverySaving] = useState(false);
  const [discoveryStatuses, setDiscoveryStatuses] = useState<Record<string, DiscoveryRuleStatus>>({});
  const [discoveringRuleId, setDiscoveringRuleId] = useState<string | null>(null);
  const [showDiscoveryLogs, setShowDiscoveryLogs] = useState(false);

  // Web metadata lookup state
  const [metaLoading, setMetaLoading] = useState(false);
  const [metaResult, setMetaResult] = useState<ShowMetadataResult | null>(null);
  const [metaNotFound, setMetaNotFound] = useState(false);
  const [metaError, setMetaError] = useState<string | null>(null);
  const [userEditedCutoff, setUserEditedCutoff] = useState(false);
  const [userEditedAliases, setUserEditedAliases] = useState(false);

  const mountedRef = useRef(true);
  const refreshTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const loadStateSeqRef = useRef(0);
  const variantReqSeqRef = useRef<Record<string, number>>({});
  const metaDebounceRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const metaReqSeqRef = useRef(0);
  const discoveryStatusSeqRef = useRef<Record<string, number>>({});
  const discoveryPollStartRef = useRef<Record<string, number>>({});
  const prevDiscoveryStatusRef = useRef<{ ruleId: string | null; status: string | undefined }>({
    ruleId: null,
    status: undefined,
  });

  // Form fields
  const [title, setTitle] = useState('');
  const [aliasesInput, setAliasesInput] = useState('');
  const [lastSeason, setLastSeason] = useState('1');
  const [lastEpisode, setLastEpisode] = useState('0');
  const [preferredQuality, setPreferredQuality] = useState(0);
  const [minQuality, setMinQuality] = useState(0);
  const [qualityWaitSecs, setQualityWaitSecs] = useState(25);
  const [sourceChannels, setSourceChannels] = useState<string[]>([]);
  const [autoNotify, setAutoNotify] = useState(true);
  const [autoSaveMe, setAutoSaveMe] = useState(true);
  const [autoDownload, setAutoDownload] = useState(false);

  const resetForm = useCallback(() => {
    setEditingRuleId(null);
    setTitle('');
    setAliasesInput('');
    setLastSeason('1');
    setLastEpisode('0');
    setPreferredQuality(0);
    setMinQuality(0);
    setQualityWaitSecs(25);
    setSourceChannels([]);
    setAutoNotify(true);
    setAutoSaveMe(true);
    setAutoDownload(false);
    setMetaResult(null);
    setMetaNotFound(false);
    setMetaError(null);
    setMetaLoading(false);
    setUserEditedCutoff(false);
    setUserEditedAliases(false);
    setShowDiscoveryConfig(false);
    if (metaDebounceRef.current) {
      clearTimeout(metaDebounceRef.current);
      metaDebounceRef.current = null;
    }
  }, []);

  const startEditRule = useCallback((rule: ExtendedSeriesRule) => {
    if (editingRuleId === rule.id) {
      resetForm();
      return;
    }
    setShowAddForm(false);
    setEditingRuleId(rule.id);
    setSelectedShowId(rule.id);
    setSelectedRuleFilter(rule.id);
    setTitle(rule.title);
    setAliasesInput((rule.aliases || []).join(', '));
    setLastSeason(String(rule.last_season ?? 0));
    setLastEpisode(String(rule.last_episode ?? 0));
    setPreferredQuality(rule.preferred_quality || 0);
    setMinQuality(rule.min_quality || 0);
    setQualityWaitSecs(rule.quality_wait_secs ?? 25);
    setSourceChannels(rule.source_channels || []);
    setAutoNotify(Boolean(rule.auto_notify));
    setAutoSaveMe(Boolean(rule.auto_save_me));
    setAutoDownload(Boolean(rule.auto_download));
    setUserEditedCutoff(true);
    setUserEditedAliases((rule.aliases || []).length > 0);
    setMetaNotFound(false);
    setMetaError(null);
    setMetaLoading(false);
    setMetaResult(
      rule.poster_url || rule.web_status || rule.overview || rule.web_seasons
        ? {
            title: rule.title,
            poster_url: rule.poster_url,
            overview: rule.overview,
            web_status: rule.web_status,
            web_seasons: rule.web_seasons,
            web_latest_season: rule.web_latest_season,
            web_latest_episode: rule.web_latest_episode,
            language: rule.language,
            genres: rule.genres,
            aliases: rule.aliases,
          }
        : null
    );
    setShowDiscoveryConfig(false);
  }, [editingRuleId, resetForm]);

  const applyMetadataToForm = useCallback(
    (meta: ShowMetadataResult, force = false) => {
      if ((force || !userEditedAliases) && Array.isArray(meta.aliases) && meta.aliases.length > 0) {
        const cleaned = meta.aliases.filter((a) => a && a.trim().toLowerCase() !== title.trim().toLowerCase());
        if (cleaned.length > 0) {
          setAliasesInput(cleaned.slice(0, 6).join(', '));
        }
      }
      if (force || !userEditedCutoff) {
        const targetS = meta.web_latest_season ?? meta.web_seasons;
        if (typeof targetS === 'number' && targetS > 0) {
          setLastSeason(String(targetS));
        }
        if (typeof meta.web_latest_episode === 'number' && meta.web_latest_episode >= 0) {
          setLastEpisode(String(meta.web_latest_episode));
        }
      }
    },
    [title, userEditedAliases, userEditedCutoff]
  );

  const fetchShowMetadata = useCallback(
    async (query: string, autoFill = true) => {
      const clean = query.trim();
      if (clean.length < 2) return;
      const reqId = ++metaReqSeqRef.current;
      setMetaLoading(true);
      setMetaNotFound(false);
      setMetaError(null);
      try {
        const res = await api.lookupShowMetadata(clean);
        if (!mountedRef.current || reqId !== metaReqSeqRef.current) return;
        const meta = res?.metadata || null;
        if (meta) {
          setMetaResult(meta);
          setMetaNotFound(false);
          if (autoFill) applyMetadataToForm(meta, false);
        } else {
          setMetaResult(null);
          setMetaNotFound(true);
        }
      } catch (err: any) {
        if (!mountedRef.current || reqId !== metaReqSeqRef.current) return;
        setMetaError(err?.message || 'Metadata lookup unavailable');
      } finally {
        if (mountedRef.current && reqId === metaReqSeqRef.current) {
          setMetaLoading(false);
        }
      }
    },
    [applyMetadataToForm]
  );

  // Debounced auto-lookup while adding a new show
  useEffect(() => {
    if (!showAddForm || editingRuleId) return;
    const clean = title.trim();
    if (clean.length < 3) {
      setMetaResult(null);
      setMetaNotFound(false);
      setMetaError(null);
      return;
    }
    if (metaDebounceRef.current) clearTimeout(metaDebounceRef.current);
    metaDebounceRef.current = setTimeout(() => {
      void fetchShowMetadata(clean, true);
    }, 550);
    return () => {
      if (metaDebounceRef.current) {
        clearTimeout(metaDebounceRef.current);
        metaDebounceRef.current = null;
      }
    };
  }, [title, showAddForm, editingRuleId, fetchShowMetadata]);

  const loadState = useCallback(async () => {
    const reqSeq = ++loadStateSeqRef.current;
    setLoading(true);
    setLoadError(null);
    try {
      const [state, cwItems] = await Promise.all([
        api.getSeriesTrackerState(120),
        api.getContinueWatching().catch(() => [] as ContinueWatchingItem[]),
      ]);
      if (!mountedRef.current || reqSeq !== loadStateSeqRef.current) return;
      setRules((state.rules || []) as ExtendedSeriesRule[]);
      setDetections(state.detections || []);
      setStatus(state.status || null);
      setContinueWatching(Array.isArray(cwItems) ? cwItems : []);
    } catch (e: any) {
      if (!mountedRef.current || reqSeq !== loadStateSeqRef.current) return;
      setLoadError(e?.message || 'Failed to load series tracker state.');
    } finally {
      if (mountedRef.current && reqSeq === loadStateSeqRef.current) setLoading(false);
    }
  }, []);

  const loadDiscoveryConfig = useCallback(async (fetchBots = true) => {
    setDiscoveryLoadingBots(fetchBots);
    try {
      const cfg = await api.getDiscoveryConfig();
      if (mountedRef.current) {
        setSelectedBotIds(Array.isArray(cfg.bot_ids) ? cfg.bot_ids.map(String) : []);
        setStaleDays(Math.min(7, Math.max(5, Number(cfg.stale_days) || 5)));
        setPublicOnly(Boolean(cfg.public_only));
      }
      if (fetchBots) {
        const botRes = await api.getDiscoveryBots();
        if (mountedRef.current) {
          setDiscoveryBots(Array.isArray(botRes.bots) ? botRes.bots : []);
          if (Array.isArray(botRes.configured_bot_ids) && botRes.configured_bot_ids.length > 0) {
            setSelectedBotIds(botRes.configured_bot_ids.map(String));
          }
        }
      }
    } catch (err: any) {
      if (mountedRef.current && fetchBots) {
        addToast({ type: 'error', title: 'Discovery Config Error', message: err?.message || 'Failed to load search bots.' });
      }
    } finally {
      if (mountedRef.current) setDiscoveryLoadingBots(false);
    }
  }, [addToast]);

  const loadDiscoveryStatus = useCallback(async (ruleId: string) => {
    const seq = (discoveryStatusSeqRef.current[ruleId] || 0) + 1;
    discoveryStatusSeqRef.current[ruleId] = seq;
    try {
      const res = await api.getShowDiscoveryStatus(ruleId, 15);
      if (mountedRef.current && discoveryStatusSeqRef.current[ruleId] === seq) {
        setDiscoveryStatuses((prev) => ({ ...prev, [ruleId]: res }));
      }
    } catch (err: any) {
      console.warn(`Failed to load discovery status for ${ruleId}:`, err?.message || err);
    }
  }, []);

  const handleToggleDiscoveryBot = useCallback((botId: string) => {
    setSelectedBotIds((prev) =>
      prev.includes(botId) ? prev.filter((id) => id !== botId) : [...prev, botId]
    );
  }, []);

  const handleSaveDiscoveryConfig = useCallback(async () => {
    setDiscoverySaving(true);
    try {
      const clampedDays = Math.min(7, Math.max(5, Number(staleDays) || 5));
      const res = await api.updateDiscoveryConfig({
        bot_ids: selectedBotIds,
        stale_days: clampedDays,
        public_only: publicOnly,
      });
      if (mountedRef.current) {
        setSelectedBotIds(Array.isArray(res.bot_ids) ? res.bot_ids.map(String) : selectedBotIds);
        setStaleDays(Math.min(7, Math.max(5, Number(res.stale_days) || clampedDays)));
        setPublicOnly(Boolean(res.public_only));
      }
      addToast({
        type: 'success',
        title: 'Search Bots Saved',
        message: `${selectedBotIds.length} bot(s) selected • Re-discover after ${clampedDays}d${publicOnly ? ' • Public only' : ''}.`,
      });
    } catch (err: any) {
      addToast({ type: 'error', title: 'Save Failed', message: err?.message || 'Could not save discovery config.' });
    } finally {
      if (mountedRef.current) setDiscoverySaving(false);
    }
  }, [selectedBotIds, staleDays, publicOnly, addToast]);

  const handleRunDiscovery = useCallback(async (ruleId: string, showTitle: string) => {
    if (discoveringRuleId) return;
    setDiscoveringRuleId(ruleId);
    discoveryPollStartRef.current[ruleId] = Date.now();
    let previousStatus: DiscoveryRuleStatus | undefined;
    discoveryStatusSeqRef.current[ruleId] = (discoveryStatusSeqRef.current[ruleId] || 0) + 1;
    setDiscoveryStatuses((prev) => {
      previousStatus = prev[ruleId];
      return {
        ...prev,
        [ruleId]: {
          ...(prev[ruleId] || { rule_id: ruleId, joined_count: 0, met_target_quality: false }),
          status: 'running',
        },
      };
    });
    try {
      const res = await api.runShowDiscovery({ rule_id: ruleId });
      const results = Array.isArray(res.results) ? res.results : [];
      const first = results[0];
      await Promise.all([loadDiscoveryStatus(ruleId), loadState()]);
      if (results.length === 0) {
        addToast({
          type: 'warning',
          title: `Discovery: ${showTitle}`,
          message: 'No discovery results returned. Check search bot configuration and try again.',
        });
      } else {
        addToast({
          type: first?.last_error ? 'warning' : 'success',
          title: `Discovery: ${showTitle}`,
          message: first?.last_error
            ? first.last_error
            : `Status: ${first?.status || 'completed'} • Joined ${first?.joined_count ?? 0}/3 chat(s)${first?.met_target_quality ? ' • Target quality met' : ''}.`,
        });
      }
    } catch (err: any) {
      const errMsg = err?.message || 'Could not run bot discovery.';
      addToast({ type: 'error', title: 'Discovery Failed', message: errMsg });
      discoveryStatusSeqRef.current[ruleId] = (discoveryStatusSeqRef.current[ruleId] || 0) + 1;
      setDiscoveryStatuses((prev) => {
        const base = prev[ruleId] || previousStatus || {
          rule_id: ruleId,
          joined_count: 0,
          met_target_quality: false,
        };
        const revertedStatus =
          previousStatus?.status && previousStatus.status !== 'running'
            ? previousStatus.status
            : 'failed';
        return {
          ...prev,
          [ruleId]: {
            ...base,
            status: revertedStatus,
            last_error: errMsg,
          },
        };
      });
      await Promise.all([loadDiscoveryStatus(ruleId), loadState()]);
    } finally {
      if (mountedRef.current) setDiscoveringRuleId(null);
    }
  }, [discoveringRuleId, loadDiscoveryStatus, loadState, addToast]);

  const watchProgressMap = useMemo(() => {
    const map = new Map<string, ContinueWatchingItem>();
    continueWatching.forEach((item) => {
      const rawCid = String(item.chat_id).trim();
      const normCid = rawCid.replace(/^-100/, '').replace(/^-/, '');
      map.set(`${rawCid}_${item.message_id}`, item);
      if (normCid !== rawCid) {
        map.set(`${normCid}_${item.message_id}`, item);
        map.set(`-100${normCid}_${item.message_id}`, item);
      }
    });
    return map;
  }, [continueWatching]);

  // Poll GET /api/system/active_streams every 3s while mounted to show blurred "Currently Streaming" overlay
  useEffect(() => {
    let active = true;
    let controller: AbortController | null = null;

    const pollActiveStreams = async () => {
      if (!active) return;
      controller?.abort();
      controller = new AbortController();
      try {
        const token = api.getStoredToken();
        const headers: Record<string, string> = { Accept: 'application/json' };
        if (token) {
          headers['Authorization'] = `Bearer ${token}`;
          headers['X-API-Key'] = token;
        }
        const res = await fetch('/api/system/active_streams', {
          credentials: 'include',
          headers,
          signal: controller.signal,
        });
        if (!res.ok || !active) return;
        const data = (await res.json()) as {
          streams?: Array<{ chat_id?: string | number; message_id?: number }>;
        };
        const nextSet = new Set<string>();
        const list = Array.isArray(data?.streams) ? data.streams : [];
        for (const s of list) {
          if (s?.chat_id === undefined || s?.chat_id === null || !Number.isFinite(Number(s?.message_id))) {
            continue;
          }
          const rawCid = String(s.chat_id).trim();
          const normCid = rawCid.replace(/^-100/, '').replace(/^-/, '');
          const mid = Number(s.message_id);
          nextSet.add(`${rawCid}_${mid}`);
          if (normCid !== rawCid) {
            nextSet.add(`${normCid}_${mid}`);
            nextSet.add(`-100${normCid}_${mid}`);
          }
        }
        if (active) {
          setActiveStreamSet(nextSet);
        }
      } catch {
        // Fail silently when offline, unauthenticated, or aborted
      }
    };

    void pollActiveStreams();
    const timer = window.setInterval(() => {
      void pollActiveStreams();
    }, 3000);

    return () => {
      active = false;
      window.clearInterval(timer);
      controller?.abort();
    };
  }, []);

  const isCurrentlyStreaming = useCallback(
    (chatId: string | number, messageId: number): boolean => {
      if (activeStreamSet.size === 0) return false;
      const rawCid = String(chatId).trim();
      const normCid = rawCid.replace(/^-100/, '').replace(/^-/, '');
      return (
        activeStreamSet.has(`${rawCid}_${messageId}`) ||
        activeStreamSet.has(`${normCid}_${messageId}`) ||
        activeStreamSet.has(`-100${normCid}_${messageId}`)
      );
    },
    [activeStreamSet]
  );

  const getWatchProgress = useCallback(
    (chatId: string | number, messageId: number): ContinueWatchingItem | undefined => {
      const rawCid = String(chatId).trim();
      const normCid = rawCid.replace(/^-100/, '').replace(/^-/, '');
      return (
        watchProgressMap.get(`${rawCid}_${messageId}`) ||
        watchProgressMap.get(`${normCid}_${messageId}`) ||
        watchProgressMap.get(`-100${normCid}_${messageId}`)
      );
    },
    [watchProgressMap]
  );

  useEffect(() => {
    const syncPlayerPref = () => {
      setDefaultPlayerPref(readStorage('tg_player_pref', 'vlc') === 'web' ? 'web' : 'vlc');
    };
    window.addEventListener('tg_player_pref_changed', syncPlayerPref);
    window.addEventListener('storage', syncPlayerPref);
    window.addEventListener('focus', syncPlayerPref);
    return () => {
      window.removeEventListener('tg_player_pref_changed', syncPlayerPref);
      window.removeEventListener('storage', syncPlayerPref);
      window.removeEventListener('focus', syncPlayerPref);
    };
  }, []);

  const scheduleLoadState = useCallback(() => {
    if (refreshTimerRef.current) {
      clearTimeout(refreshTimerRef.current);
    }
    refreshTimerRef.current = setTimeout(() => {
      refreshTimerRef.current = null;
      if (mountedRef.current) {
        void loadState();
      }
    }, 180);
  }, [loadState]);

  useEffect(() => {
    mountedRef.current = true;
    const timer = setTimeout(() => {
      if (mountedRef.current) {
        void loadState();
      }
    }, 0);
    const unsubEp = socketService.onSeriesEpisode(() => {
      scheduleLoadState();
    });
    const unsubUpd = socketService.onSeriesTrackerUpdate((payload: any) => {
      if (payload && payload.reason === 'variant_selected' && payload.detection?.id) {
        const updated = payload.detection as TrackedEpisodeRelease;
        setDetections((prev) =>
          prev.map((d) => (d.id === updated.id ? { ...d, ...updated } : d))
        );
      } else if (payload && payload.reason === 'playback_completed') {
        const seriesTitle = String(payload.series_title || payload.title || 'Tracked Episode');
        const episodeLabel = String(payload.episode_label || '');
        addToast({
          type: 'success',
          title: 'Auto-Marked Watched',
          message: `${seriesTitle}${episodeLabel ? ` ${episodeLabel}` : ''} reached ≥90% playback.`,
        });
      }
      scheduleLoadState();
    });
    return () => {
      clearTimeout(timer);
      mountedRef.current = false;
      if (refreshTimerRef.current) {
        clearTimeout(refreshTimerRef.current);
        refreshTimerRef.current = null;
      }
      unsubEp();
      unsubUpd();
    };
  }, [loadState, scheduleLoadState, addToast]);

  const handleSaveRule = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!title.trim()) {
      addToast({ type: 'warning', title: 'Missing Title', message: 'Enter a series name such as "Heart Beat".' });
      return;
    }

    setScanning(true);
    try {
      const aliases = aliasesInput
        .split(',')
        .map((a) => a.trim())
        .filter(Boolean);
      const seasonNum = Math.max(0, Number(lastSeason) || 0);
      const epNum = Math.max(0, Number(lastEpisode) || 0);

      const metaPatch = metaResult
        ? {
            poster_url: metaResult.poster_url ?? null,
            overview: metaResult.overview ?? null,
            web_status: metaResult.web_status ?? null,
            web_seasons: metaResult.web_seasons ?? null,
            web_latest_season: metaResult.web_latest_season ?? null,
            web_latest_episode: metaResult.web_latest_episode ?? null,
            language: metaResult.language ?? null,
            genres: Array.isArray(metaResult.genres) ? metaResult.genres : [],
          }
        : {};

      let savedRule: TrackedSeriesRule;
      let foundCount = 0;

      if (editingRuleId) {
        const res = await api.updateSeriesRule(editingRuleId, {
          title: title.trim(),
          aliases,
          last_season: seasonNum,
          last_episode: epNum,
          min_quality: minQuality,
          preferred_quality: preferredQuality,
          quality_wait_secs: qualityWaitSecs,
          source_channels: sourceChannels,
          auto_notify: autoNotify,
          auto_save_me: autoSaveMe,
          auto_download: autoDownload,
          scan_now: true,
          ...metaPatch,
        });
        savedRule = res.rule;
        foundCount = res.scan?.matched || 0;
      } else {
        const res = await api.upsertSeriesRule({
          title: title.trim(),
          aliases,
          last_season: seasonNum,
          last_episode: epNum,
          min_quality: minQuality,
          preferred_quality: preferredQuality,
          quality_wait_secs: qualityWaitSecs,
          source_channels: sourceChannels,
          auto_notify: autoNotify,
          auto_save_me: autoSaveMe,
          auto_download: autoDownload,
          enabled: true,
          scan_now: true,
          ...metaPatch,
        });
        savedRule = res.rule;
        foundCount = res.scan?.matched || 0;
        setSelectedShowId(savedRule.id);
        setSelectedRuleFilter(savedRule.id);
      }

      addToast({
        type: 'success',
        title: `${editingRuleId ? 'Updated' : 'Tracking'} "${savedRule.title}"`,
        message:
          foundCount > 0
            ? `Found ${foundCount} matching episode(s) after ${formatCutoffBadge(savedRule.last_season, savedRule.last_episode)}.`
            : `Watching Telegram for episodes after ${formatCutoffBadge(savedRule.last_season, savedRule.last_episode)}.`,
      });
      resetForm();
      setShowAddForm(false);
      await loadState();
    } catch (err: any) {
      addToast({ type: 'error', title: 'Failed to Save Show', message: err.message });
    } finally {
      setScanning(false);
    }
  };

  const handleScanNow = async (ruleId?: string) => {
    setScanning(true);
    try {
      const res: any = await api.scanSeriesNow(ruleId ? { rule_id: ruleId } : {});
      const nowSec = Math.floor(Date.now() / 1000);
      setLastScanNotice({
        scannedChats: typeof res.scanned_chats === 'number' ? res.scanned_chats : undefined,
        globalHits: typeof res.global_hits === 'number' ? res.global_hits : undefined,
        matched: typeof res.matched === 'number' ? res.matched : undefined,
        timestamp: nowSec,
        reason: res.reason || null,
        cooldownRemaining: res.cooldown_remaining,
        error: res.last_error || null,
      });
      if (res.reason === 'flood_wait_cooldown') {
        addToast({
          type: 'warning',
          title: 'Telegram Rate Limit Cooldown',
          message: `Paused for ${res.cooldown_remaining || 30}s to respect Telegram FloodWait. Try again shortly.`,
        });
      } else if (res.reason === 'no_enabled_rules') {
        addToast({
          type: 'info',
          title: 'No Active Rules',
          message: 'Enable at least one series watch rule before scanning.',
        });
      } else if (res.reason === 'no_client') {
        addToast({
          type: 'warning',
          title: 'Telegram Not Connected',
          message: 'Connect your Telegram account in Settings first.',
        });
      } else {
        addToast({
          type: res.matched > 0 ? 'success' : 'info',
          title: 'Series Scan Complete',
          message:
            res.matched > 0
              ? `Fetched ${res.matched} episode(s) across ${res.scanned_chats} chat(s)${res.global_hits ? ` + ${res.global_hits} search hit(s)` : ''}.`
              : `Scanned ${res.scanned_chats} chat(s)${res.global_hits ? ` + ${res.global_hits} search hit(s)` : ''}. No newer episodes matched yet.`,
        });
      }
      await loadState();
    } catch (err: any) {
      addToast({ type: 'error', title: 'Scan Failed', message: err.message });
      setLastScanNotice({
        timestamp: Math.floor(Date.now() / 1000),
        error: err?.message || 'Scan failed',
      });
    } finally {
      setScanning(false);
    }
  };

  const handleToggleRuleField = async (
    rule: ExtendedSeriesRule,
    field: 'enabled' | 'auto_notify' | 'auto_save_me' | 'auto_download'
  ) => {
    const key = `rule_${rule.id}_${field}`;
    if (busyActionId) return;
    setBusyActionId(key);
    try {
      const nextVal = !rule[field];
      await api.updateSeriesRule(rule.id, {
        [field]: nextVal,
        scan_now: field === 'enabled' && nextVal,
      });
      await loadState();
    } catch (err: any) {
      addToast({ type: 'error', title: 'Update Failed', message: err.message });
    } finally {
      if (mountedRef.current) setBusyActionId(null);
    }
  };

  const handleDeleteRule = async (rule: ExtendedSeriesRule) => {
    const key = `delete_${rule.id}`;
    if (busyActionId) return;
    setConfirmDeleteRuleId(null);
    setBusyActionId(key);
    try {
      await api.deleteSeriesRule(rule.id);
      if (editingRuleId === rule.id) {
        resetForm();
        setShowAddForm(false);
      }
      if (selectedRuleFilter === rule.id) {
        setSelectedRuleFilter(null);
      }
      if (selectedShowId === rule.id) {
        setSelectedShowId(null);
      }
      addToast({ type: 'info', title: 'Stopped Tracking', message: `Removed "${rule.title}" from watchlist.` });
      await loadState();
    } catch (err: any) {
      addToast({ type: 'error', title: 'Delete Failed', message: err.message });
    } finally {
      if (mountedRef.current) setBusyActionId(null);
    }
  };

  const handleDetectionAction = async (
    det: TrackedEpisodeRelease,
    action: 'save_me' | 'download' | 'watched' | 'unwatch'
  ) => {
    setBusyActionId(`${det.id}_${action}`);
    try {
      await api.triggerSeriesDetectionAction(det.id, action);
      const messages = {
        save_me: `Saved ${det.series_title} ${det.episode_label} to Saved Messages.`,
        download: `Sent ${det.quality_label} release to download manager.`,
        watched: `Marked ${det.episode_label} watched and moved to Watched tab.`,
        unwatch: `Restored ${det.episode_label} to Active tab.`,
      };
      addToast({ type: 'success', title: 'Action Complete', message: messages[action] });
      await loadState();
    } catch (err: any) {
      addToast({ type: 'error', title: 'Action Failed', message: err.message });
    } finally {
      if (mountedRef.current) setBusyActionId(null);
    }
  };

  const handleDismissDetection = async (det: TrackedEpisodeRelease) => {
    setBusyActionId(`${det.id}_dismiss`);
    try {
      await api.deleteSeriesDetection(det.id);
      await loadState();
    } catch (err: any) {
      addToast({ type: 'error', title: 'Dismiss Failed', message: err.message });
    } finally {
      if (mountedRef.current) setBusyActionId(null);
    }
  };

  const handleMarkRuleWatched = async (ruleId: string, titleLabel: string) => {
    setBusyActionId(`mark_all_${ruleId}`);
    try {
      const res = await api.markSeriesRuleWatched(ruleId);
      addToast({
        type: 'success',
        title: `Updated "${titleLabel}"`,
        message: `Marked ${res.marked_count} episode(s) watched and moved to Watched tab.`,
      });
      await loadState();
    } catch (err: any) {
      addToast({ type: 'error', title: 'Update Failed', message: err.message });
    } finally {
      if (mountedRef.current) setBusyActionId(null);
    }
  };

  const handleMarkSeasonWatched = async (ruleId: string, seasonNumber: number, seasonLabel: string) => {
    setBusyActionId(`mark_season_${ruleId}_${seasonNumber}`);
    try {
      const res = await api.markSeriesSeasonWatched(ruleId, seasonNumber);
      addToast({
        type: 'success',
        title: `${seasonLabel} Marked Watched`,
        message: `Moved ${res.marked_count} episode(s) to Watched tab.`,
      });
      await loadState();
    } catch (err: any) {
      addToast({ type: 'error', title: 'Season Update Failed', message: err?.message || 'Could not mark season watched.' });
    } finally {
      if (mountedRef.current) setBusyActionId(null);
    }
  };

  const handleToggleSeasonEnded = async (
    ruleId: string,
    seasonNumber: number,
    seasonLabel: string,
    currentlyEnded: boolean
  ) => {
    setBusyActionId(`end_season_${ruleId}_${seasonNumber}`);
    try {
      await api.endSeriesSeason(ruleId, seasonNumber, !currentlyEnded);
      addToast({
        type: 'info',
        title: !currentlyEnded ? `${seasonLabel} Ended` : `${seasonLabel} Reopened`,
        message: !currentlyEnded
          ? `Stopped tracking new episodes in ${seasonLabel}.`
          : `Resumed tracking ${seasonLabel}.`,
      });
      await loadState();
    } catch (err: any) {
      addToast({ type: 'error', title: 'Season Update Failed', message: err?.message || 'Could not update season status.' });
    } finally {
      if (mountedRef.current) setBusyActionId(null);
    }
  };

  const handleClearWatched = async (ruleIdOverride?: string) => {
    setBusyActionId('clear_watched');
    try {
      const targetRuleId = ruleIdOverride !== undefined ? ruleIdOverride : selectedRuleFilter || undefined;
      const res = await api.clearWatchedSeriesDetections(targetRuleId);
      addToast({ type: 'info', title: 'Cleared Watched', message: `Removed ${res.cleared} watched entry(s).` });
      await loadState();
    } catch (err: any) {
      addToast({ type: 'error', title: 'Clear Failed', message: err.message });
    } finally {
      if (mountedRef.current) setBusyActionId(null);
    }
  };

  const handleLaunchVlc = async (det: TrackedEpisodeRelease) => {
    try {
      await api.launchVlc(det.chat_id, det.message_id, det.filename);
      addToast({ type: 'success', title: 'Opening in VLC', message: `${det.series_title} ${det.episode_label} (${det.quality_label})` });
    } catch (err: any) {
      addToast({ type: 'error', title: 'VLC Error', message: err.message });
    }
  };

  const handlePlay = (det: TrackedEpisodeRelease, forceBrowser: boolean = false) => {
    const playerPref = readStorage('tg_player_pref', 'vlc');
    if (playerPref === 'vlc' && !forceBrowser) {
      void handleLaunchVlc(det);
      return;
    }
    const prog = getWatchProgress(det.chat_id, det.message_id);
    const resumeSec = prog ? (prog.playback_seconds || prog.last_position_seconds || 0) : 0;
    const videoObj: CinemaVideo = {
      chat_id: det.chat_id,
      message_id: det.message_id,
      filename: det.filename,
      size: det.file_size || 0,
      playback_seconds: resumeSec,
      last_chunk_index: prog?.last_chunk_index,
      last_byte_offset: prog?.last_byte_offset,
    };
    if (onPlayVideo) {
      onPlayVideo(videoObj);
    } else {
      setPreviewVideo(videoObj);
    }
  };

  const activeDetections = useMemo(
    () =>
      detections
        .filter((d) => d.status !== 'watched')
        .sort((a, b) => a.season - b.season || a.episode_start - b.episode_start || b.updated_at - a.updated_at),
    [detections]
  );

  // Build Active (activeCount > 0) and Caught Up (0 active EPs) show groups.
  // Seasons inside each show include both unwatched and watched episodes so watched
  // episodes render lightly faded below a single horizontal divider inside the show view.
  const { activeShowGroups, caughtUpShowGroups } = useMemo(() => {
    const ruleById = new Map(rules.map((r) => [r.id, r]));
    const grouped = new Map<string, TrackedEpisodeRelease[]>();

    for (const rule of rules) {
      grouped.set(rule.id, []);
    }
    for (const det of detections) {
      const key = det.rule_id || det.series_title || 'unknown';
      const arr = grouped.get(key);
      if (arr) arr.push(det);
      else grouped.set(key, [det]);
    }

    const buildSeasons = (dets: TrackedEpisodeRelease[]) => {
      const sorted = [...dets].sort(
        (a, b) => a.season - b.season || a.episode_start - b.episode_start || b.updated_at - a.updated_at
      );
      const seasonMap = new Map<number, TrackedEpisodeRelease[]>();
      for (const det of sorted) {
        const sNum = det.season || 1;
        const arr = seasonMap.get(sNum);
        if (arr) arr.push(det);
        else seasonMap.set(sNum, [det]);
      }
      return Array.from(seasonMap.entries())
        .sort(([a], [b]) => a - b)
        .map(([seasonNumber, episodes]) => {
          const unwatchedEpisodes = episodes.filter((e) => e.status !== 'watched');
          const watchedEpisodes = episodes.filter((e) => e.status === 'watched');
          return {
            seasonNumber,
            seasonLabel: seasonNumber === 0 ? 'Specials' : `Season ${seasonNumber}`,
            episodes,
            unwatchedEpisodes,
            watchedEpisodes,
            totalBytes: episodes.reduce((sum, ep) => sum + (ep.file_size || 0), 0),
          };
        });
    };

    type ShowGroup = {
      id: string;
      title: string;
      rule: ExtendedSeriesRule | null;
      allCount: number;
      activeCount: number;
      watchedCount: number;
      visibleCount: number;
      seasons: ReturnType<typeof buildSeasons>;
      totalBytes: number;
      latestTimestamp: number;
      latestDateFormatted: string;
      leadDetection: TrackedEpisodeRelease | null;
    };

    const activeList: ShowGroup[] = [];
    const caughtUpList: ShowGroup[] = [];

    for (const [key, allDets] of grouped.entries()) {
      const rule = ruleById.get(key) || null;
      const showTitle = rule?.title || allDets[0]?.series_title || 'Unknown Series';
      const activeDets = allDets.filter((d) => d.status !== 'watched');
      const watchedDets = allDets.filter((d) => d.status === 'watched');
      const latestTimestamp = allDets.reduce(
        (maxTs, d) => Math.max(maxTs, d.posted_at || d.detected_at || d.updated_at || 0),
        0
      );

      if (activeDets.length > 0) {
        activeList.push({
          id: rule?.id || key,
          title: showTitle,
          rule,
          allCount: allDets.length,
          activeCount: activeDets.length,
          watchedCount: watchedDets.length,
          visibleCount: activeDets.length,
          seasons: buildSeasons(allDets),
          totalBytes: activeDets.reduce((sum, d) => sum + (d.file_size || 0), 0),
          latestTimestamp,
          latestDateFormatted: latestTimestamp ? formatMediaDate(latestTimestamp) : '',
          leadDetection: activeDets[0] || allDets[0] || null,
        });
      } else if (rule) {
        caughtUpList.push({
          id: rule.id,
          title: showTitle,
          rule,
          allCount: allDets.length,
          activeCount: 0,
          watchedCount: watchedDets.length,
          visibleCount: watchedDets.length,
          seasons: buildSeasons(allDets),
          totalBytes: watchedDets.reduce((sum, d) => sum + (d.file_size || 0), 0),
          latestTimestamp,
          latestDateFormatted: latestTimestamp ? formatMediaDate(latestTimestamp) : '',
          leadDetection: allDets[0] || null,
        });
      }
    }

    activeList.sort((a, b) => {
      if (b.latestTimestamp !== a.latestTimestamp) return b.latestTimestamp - a.latestTimestamp;
      const aEnabled = a.rule?.enabled ?? true;
      const bEnabled = b.rule?.enabled ?? true;
      if (aEnabled !== bEnabled) return aEnabled ? -1 : 1;
      return a.title.localeCompare(b.title);
    });

    caughtUpList.sort((a, b) => {
      const aEnabled = a.rule?.enabled ?? true;
      const bEnabled = b.rule?.enabled ?? true;
      if (aEnabled !== bEnabled) return aEnabled ? -1 : 1;
      return a.title.localeCompare(b.title);
    });

    return {
      activeShowGroups: activeList,
      caughtUpShowGroups: caughtUpList,
    };
  }, [detections, rules]);

  const allShowGroups = useMemo(
    () => [...activeShowGroups, ...caughtUpShowGroups],
    [activeShowGroups, caughtUpShowGroups]
  );

  const totalUnseen = useMemo(
    () =>
      allShowGroups.reduce((sum, show) => {
        const count =
          typeof show.rule?.unseen_count === 'number'
            ? Math.max(0, show.rule.unseen_count)
            : show.activeCount;
        return sum + count;
      }, 0),
    [allShowGroups]
  );

  const activeShow = useMemo(() => {
    if (allShowGroups.length === 0) return null;
    const targetId = selectedShowId || selectedRuleFilter;
    return (targetId ? allShowGroups.find((g) => g.id === targetId) : null) || allShowGroups[0];
  }, [allShowGroups, selectedRuleFilter, selectedShowId]);

  const handleSelectVariant = useCallback(
    async (
      slotKey: string,
      canonicalDet: TrackedEpisodeRelease,
      variant: TrackedEpisodeVariant
    ) => {
      if (
        String(variant.chat_id) === String(canonicalDet.chat_id) &&
        variant.message_id === canonicalDet.message_id
      ) {
        setSelectedVariantBySlot((prev) => {
          if (!(slotKey in prev)) return prev;
          const next = { ...prev };
          delete next[slotKey];
          return next;
        });
        return;
      }

      const prevSelectedId = selectedVariantBySlot[slotKey];
      const prevDet = canonicalDet;
      setSelectedVariantBySlot((prev) => ({ ...prev, [slotKey]: variant.id }));
      setDetections((prev) =>
        prev.map((d) =>
          d.id === canonicalDet.id ? applyVariantToDetection(d, variant) : d
        )
      );

      const isPersistedVariant = Boolean(
        canonicalDet.variants?.some((v) => v.id === variant.id)
      );
      if (!isPersistedVariant) return;

      const reqSeq = (variantReqSeqRef.current[canonicalDet.id] || 0) + 1;
      variantReqSeqRef.current[canonicalDet.id] = reqSeq;

      try {
        const res = await api.selectDetectionVariant(canonicalDet.id, variant.id);
        if (!mountedRef.current || variantReqSeqRef.current[canonicalDet.id] !== reqSeq) {
          return;
        }
        if (res?.detection) {
          setDetections((prev) =>
            prev.map((d) => (d.id === res.detection.id ? { ...d, ...res.detection } : d))
          );
        }
        setSelectedVariantBySlot((prev) => {
          if (prev[slotKey] !== variant.id) return prev;
          const next = { ...prev };
          delete next[slotKey];
          return next;
        });
      } catch (err: any) {
        if (!mountedRef.current || variantReqSeqRef.current[canonicalDet.id] !== reqSeq) {
          return;
        }
        setDetections((prev) =>
          prev.map((d) => (d.id === prevDet.id ? prevDet : d))
        );
        setSelectedVariantBySlot((prev) => {
          const next = { ...prev };
          if (prevSelectedId === undefined) delete next[slotKey];
          else next[slotKey] = prevSelectedId;
          return next;
        });
        addToast({
          type: 'error',
          title: 'Quality Switch Failed',
          message: err?.message || 'Could not switch episode quality.',
        });
      }
    },
    [selectedVariantBySlot, addToast]
  );

  const handleLaunchAutoPlaylist = async () => {
    if (!activeShow || !activeShow.rule) return;
    try {
      setAutoPlaylistLaunching(true);
      const currentSeasonNum =
        activeSeasons[activeShow.id] ?? activeShow.seasons[0]?.seasonNumber ?? 1;
      const currentSeason =
        activeShow.seasons.find((s) => s.seasonNumber === currentSeasonNum) || activeShow.seasons[0] || null;
      if (!currentSeason?.episodes?.length) {
        addToast({ type: 'error', title: 'Auto Playlist', message: `No episodes found for ${activeShow.title}.` });
        return;
      }
      const unwatched = currentSeason.episodes.filter((d) => (d.status ?? 'detected') !== 'watched');
      unwatched.sort((a, b) => (a.episode_start || 0) - (b.episode_start || 0));
      if (!unwatched.length) {
        addToast({ type: 'info', title: 'Auto Playlist', message: `All ${currentSeason.seasonLabel} episodes already watched.` });
        return;
      }
      const items: CinemaVideo[] = unwatched.map((d) => {
        const slotKey = getEpisodeSlotKey(activeShow.id, d);
        const variants = buildEpisodeVariants([d]);
        const chosen = findActiveVariant(d, variants, selectedVariantBySlot[slotKey]);
        return {
          chat_id: chosen.chat_id,
          message_id: chosen.message_id,
          filename: chosen.filename,
          series_name: d.series_title,
          season: d.season,
          episode: d.episode_start,
          file_size: chosen.file_size || 0,
          size: chosen.file_size || 0,
          playback_seconds: 0,
          title: d.episode_label,
        };
      });
      await api.launchVlcBatch(items, `${activeShow.title} — ${currentSeason.seasonLabel}`);
      addToast({ type: 'success', title: 'Auto Playlist → VLC', message: `${unwatched.length} episode(s) queued for ${activeShow.title}` });
    } catch (err: any) {
      addToast({ type: 'error', title: 'VLC Error', message: err?.message || 'Failed to launch VLC playlist' });
    } finally {
      setAutoPlaylistLaunching(false);
    }
  };

  const activeRuleId = activeShow?.rule?.id || null;
  const activeRuleDiscoveryStatus = activeRuleId ? discoveryStatuses[activeRuleId]?.status : undefined;

  useEffect(() => {
    setShowDiscoveryLogs(false);
    if (activeRuleId) {
      void loadDiscoveryStatus(activeRuleId);
    }
  }, [activeRuleId, loadDiscoveryStatus]);

  useEffect(() => {
    if (!activeRuleId) {
      prevDiscoveryStatusRef.current = { ruleId: null, status: undefined };
      return;
    }
    const prev = prevDiscoveryStatusRef.current;
    if (
      prev.ruleId === activeRuleId &&
      prev.status === 'running' &&
      activeRuleDiscoveryStatus !== undefined &&
      activeRuleDiscoveryStatus !== 'running'
    ) {
      void loadState();
    }
    prevDiscoveryStatusRef.current = { ruleId: activeRuleId, status: activeRuleDiscoveryStatus };
  }, [activeRuleId, activeRuleDiscoveryStatus, loadState]);

  // Poll discovery status while running, with a graceful 90s timeout guard for stuck 'running' rows
  useEffect(() => {
    if (!activeRuleId || activeRuleDiscoveryStatus !== 'running') return;
    if (!discoveryPollStartRef.current[activeRuleId]) {
      discoveryPollStartRef.current[activeRuleId] = Date.now();
    }
    const timer = setInterval(() => {
      if (!mountedRef.current) return;
      const elapsed = Date.now() - (discoveryPollStartRef.current[activeRuleId] || 0);
      if (elapsed > 90_000) {
        clearInterval(timer);
        return;
      }
      void loadDiscoveryStatus(activeRuleId);
    }, 3000);
    return () => clearInterval(timer);
  }, [activeRuleId, activeRuleDiscoveryStatus, loadDiscoveryStatus]);

  const handlePickChat = (chat: ChatItem) => {
    const ch = chat.username ? `@${chat.username}` : String(chat.id);
    setSourceChannels((prev) => (prev.includes(ch) ? prev : [...prev, ch]));
  };

  // Shared Search Bots configuration panel (ONLY rendered inside Add or Edit context!)
  const renderDiscoveryConfigPanel = () => {
    if (!showDiscoveryConfig) return null;
    return (
      <div className="p-3 rounded-xl border border-primary/25 bg-card/90 space-y-2.5">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div className="flex items-center gap-2">
            <Bot className="w-3.5 h-3.5 text-primary shrink-0" />
            <span className="text-xs font-semibold text-foreground">Search Bots &amp; Auto-Join Discovery</span>
          </div>
          <div className="flex items-center gap-1.5">
            <Button
              type="button"
              size="sm"
              variant="ghost"
              disabled={discoveryLoadingBots}
              onClick={() => void loadDiscoveryConfig(true)}
              className="h-6.5 px-2 text-[11px] gap-1 cursor-pointer"
            >
              <RefreshCw className={`w-3 h-3 ${discoveryLoadingBots ? 'animate-spin' : ''}`} />
              <span>Refresh</span>
            </Button>
            <Button
              type="button"
              size="sm"
              variant="default"
              disabled={discoverySaving}
              onClick={() => void handleSaveDiscoveryConfig()}
              className="h-6.5 px-2.5 text-[11px] gap-1 cursor-pointer"
            >
              <Check className="w-3 h-3" />
              <span>{discoverySaving ? 'Saving...' : 'Save Bots'}</span>
            </Button>
          </div>
        </div>

        {discoveryLoadingBots ? (
          <div className="text-[11px] text-muted-foreground py-1">Loading bot dialogs...</div>
        ) : discoveryBots.length === 0 ? (
          <div className="text-[11px] text-muted-foreground py-1">
            No bot dialogs detected. Start a chat with a search bot in Telegram, then click Refresh.
          </div>
        ) : (
          <div className="flex flex-wrap gap-1.5 max-h-24 overflow-y-auto pr-1">
            {discoveryBots.map((bot) => {
              const botId = String(bot.id);
              const checked = selectedBotIds.includes(botId);
              return (
                <label
                  key={botId}
                  className={`inline-flex items-center gap-1.5 text-[11px] px-2 py-0.5 rounded-lg border cursor-pointer transition-colors ${
                    checked
                      ? 'border-primary/50 bg-primary/10 text-primary font-medium'
                      : 'border-border/60 bg-background/60 text-muted-foreground hover:text-foreground'
                  }`}
                >
                  <Checkbox
                    checked={checked}
                    onCheckedChange={() => handleToggleDiscoveryBot(botId)}
                    className="h-3 w-3"
                  />
                  <span className="truncate max-w-[160px]">{bot.title || bot.username || botId}</span>
                  {bot.username && <span className="text-[9px] opacity-70">@{bot.username}</span>}
                </label>
              );
            })}
          </div>
        )}

        <div className="flex flex-wrap items-center justify-between gap-2 pt-1.5 border-t border-border/30">
          <label className="inline-flex items-center gap-1.5 text-[11px] text-foreground cursor-pointer">
            <Checkbox
              checked={publicOnly}
              onCheckedChange={(v) => setPublicOnly(Boolean(v))}
              className="h-3 w-3"
            />
            <ShieldCheck className="w-3 h-3 text-emerald-600 dark:text-emerald-400 shrink-0" />
            <span>Public chats only</span>
          </label>
          <label className="inline-flex items-center gap-1.5 text-[11px] text-muted-foreground">
            <span>Re-discover:</span>
            <select
              value={staleDays}
              onChange={(e) => setStaleDays(Math.min(7, Math.max(5, Number(e.target.value) || 5)))}
              className="h-6.5 rounded-md border border-border/60 bg-background px-1.5 text-[11px] text-foreground"
              aria-label="Stale re-discovery threshold in days"
            >
              <option value={5}>5d</option>
              <option value={6}>6d</option>
              <option value={7}>7d</option>
            </select>
          </label>
        </div>
      </div>
    );
  };

  // Shared metadata preview card for Add / Edit forms
  const renderMetadataPreview = () => {
    if (metaLoading) {
      return (
        <div className="flex items-center gap-2 px-3 py-2 rounded-lg border border-border/50 bg-muted/30 text-[11px] text-muted-foreground">
          <Loader2 className="w-3.5 h-3.5 animate-spin text-primary shrink-0" />
          <span>Looking up show details from web...</span>
        </div>
      );
    }
    if (metaError) {
      return (
        <div className="px-3 py-1.5 rounded-lg border border-amber-500/30 bg-amber-500/10 text-[11px] text-amber-800 dark:text-amber-300">
          {metaError}
        </div>
      );
    }
    if (metaNotFound) {
      return (
        <div className="px-3 py-1.5 rounded-lg border border-border/50 bg-muted/25 text-[11px] text-muted-foreground">
          No web metadata found for &ldquo;{title.trim()}&rdquo;. You can still track it manually.
        </div>
      );
    }
    if (!metaResult) return null;

    const year = extractYear(metaResult.premiered);
    const latestStr =
      metaResult.web_latest_season && metaResult.web_latest_episode !== undefined && metaResult.web_latest_episode !== null
        ? formatCutoffBadge(metaResult.web_latest_season, metaResult.web_latest_episode)
        : null;

    return (
      <div className="flex gap-3 p-2.5 rounded-xl border border-primary/25 bg-primary/5">
        {metaResult.poster_url ? (
          <img
            src={metaResult.poster_url}
            alt={metaResult.title}
            className="w-12 h-[72px] rounded-md object-cover border border-border/60 shrink-0 bg-zinc-900"
            onError={(e) => {
              (e.currentTarget as HTMLElement).style.display = 'none';
            }}
          />
        ) : (
          <div className="w-12 h-[72px] rounded-md bg-muted border border-border/60 shrink-0 flex items-center justify-center text-[10px] font-bold text-primary/80">
            {getSeriesInitials(metaResult.title || title)}
          </div>
        )}
        <div className="min-w-0 flex-1 space-y-1">
          <div className="flex flex-wrap items-center gap-1.5">
            <span className="text-xs font-semibold text-foreground truncate">{metaResult.title}</span>
            {year && <span className="text-[10px] text-muted-foreground font-mono">({year})</span>}
            {metaResult.web_status && (
              <Badge variant="outline" className={`text-[9px] h-4 px-1.5 ${getWebStatusBadgeClass(metaResult.web_status)}`}>
                {metaResult.web_status}
              </Badge>
            )}
            {metaResult.language && (
              <Badge variant="secondary" className="text-[9px] h-4 px-1.5">
                {metaResult.language}
              </Badge>
            )}
          </div>
          <div className="flex flex-wrap items-center gap-x-2 gap-y-0.5 text-[10px] text-muted-foreground font-mono">
            {metaResult.web_seasons ? <span>{metaResult.web_seasons} Season{metaResult.web_seasons === 1 ? '' : 's'}</span> : null}
            {latestStr && <span>• Latest {latestStr}</span>}
            {metaResult.network && <span>• {metaResult.network}</span>}
            {Array.isArray(metaResult.genres) && metaResult.genres.length > 0 && (
              <span className="font-sans">• {metaResult.genres.slice(0, 3).join(', ')}</span>
            )}
          </div>
          {metaResult.overview && (
            <p className="text-[10px] text-muted-foreground line-clamp-2 leading-snug">
              {metaResult.overview}
            </p>
          )}
          <div className="flex items-center gap-2 pt-0.5">
            <button
              type="button"
              onClick={() => applyMetadataToForm(metaResult, true)}
              className="text-[10px] text-primary hover:underline inline-flex items-center gap-1 cursor-pointer font-medium"
            >
              <Sparkles className="w-2.5 h-2.5" />
              Apply season/ep &amp; aliases
            </button>
          </div>
        </div>
      </div>
    );
  };

  // Shared Add/Edit form body
  const renderRuleForm = (mode: 'add' | 'edit') => (
    <form
      onSubmit={handleSaveRule}
      className={
        mode === 'edit'
          ? 'p-3.5 rounded-xl border border-primary/30 bg-background/80 space-y-3 mt-2'
          : 'shrink-0 p-3.5 rounded-xl border border-primary/30 bg-background/80 space-y-3'
      }
    >
      <div className="flex flex-wrap items-center justify-between gap-2">
        <span className="text-xs font-semibold text-foreground">
          {mode === 'edit' ? `Edit Settings: ${title}` : 'Track New Series'}
        </span>
        <div className="flex items-center gap-2">
          <span className="text-[11px] font-mono text-primary">
            {formatNextPreview(lastSeason, lastEpisode)}
          </span>
          <button
            type="button"
            onClick={() => {
              resetForm();
              if (mode === 'add') setShowAddForm(false);
            }}
            className="text-muted-foreground hover:text-foreground p-0.5 cursor-pointer"
            aria-label="Close form"
          >
            <X className="w-3.5 h-3.5" />
          </button>
        </div>
      </div>

      <div className="grid grid-cols-1 md:grid-cols-4 gap-2.5">
        <div className="md:col-span-2 space-y-1">
          <label htmlFor={`sw-title-${mode}`} className="text-[11px] font-medium text-muted-foreground">
            Series / Show Title
          </label>
          <div className="flex items-center gap-1.5">
            <Input
              id={`sw-title-${mode}`}
              placeholder="e.g. Heart Beat"
              value={title}
              onChange={(e) => setTitle(e.target.value)}
              className="h-8 text-xs flex-1"
            />
            <Button
              type="button"
              variant="outline"
              size="sm"
              disabled={metaLoading || title.trim().length < 2}
              onClick={() => void fetchShowMetadata(title, mode === 'add')}
              className="h-8 px-2.5 text-[11px] gap-1 shrink-0 cursor-pointer"
              title="Fetch poster, status, seasons & aliases from web"
            >
              {metaLoading ? <Loader2 className="w-3 h-3 animate-spin" /> : <Sparkles className="w-3 h-3" />}
              <span className="hidden sm:inline">Fetch Details</span>
            </Button>
          </div>
        </div>
        <div className="space-y-1">
          <label htmlFor={`sw-season-${mode}`} className="text-[11px] font-medium text-muted-foreground">
            Target Season
          </label>
          <Input
            id={`sw-season-${mode}`}
            type="number"
            min={0}
            max={99}
            value={lastSeason}
            onChange={(e) => {
              setUserEditedCutoff(true);
              setLastSeason(e.target.value);
            }}
            className="h-8 text-xs"
          />
        </div>
        <div className="space-y-1">
          <label htmlFor={`sw-episode-${mode}`} className="text-[11px] font-medium text-muted-foreground">
            After Episode
          </label>
          <Input
            id={`sw-episode-${mode}`}
            type="number"
            min={0}
            max={9999}
            value={lastEpisode}
            onChange={(e) => {
              setUserEditedCutoff(true);
              setLastEpisode(e.target.value);
            }}
            className="h-8 text-xs"
          />
        </div>
      </div>

      {renderMetadataPreview()}

      <div className="grid grid-cols-1 md:grid-cols-3 gap-2.5">
        <div className="space-y-1">
          <label htmlFor={`sw-pref-q-${mode}`} className="text-[11px] font-medium text-muted-foreground">
            Quality Picker
          </label>
          <select
            id={`sw-pref-q-${mode}`}
            value={preferredQuality}
            onChange={(e) => setPreferredQuality(Number(e.target.value))}
            className="w-full h-8 rounded-md border border-input bg-background text-foreground px-2.5 text-xs focus:outline-none focus:ring-1 focus:ring-primary cursor-pointer"
          >
            {QUALITY_TARGET_OPTIONS.map((opt) => (
              <option key={opt.value} value={opt.value} className="bg-card text-foreground">
                {opt.label}
              </option>
            ))}
          </select>
        </div>
        <div className="space-y-1">
          <label htmlFor={`sw-min-q-${mode}`} className="text-[11px] font-medium text-muted-foreground">
            Min Resolution
          </label>
          <select
            id={`sw-min-q-${mode}`}
            value={minQuality}
            onChange={(e) => setMinQuality(Number(e.target.value))}
            className="w-full h-8 rounded-md border border-input bg-background text-foreground px-2.5 text-xs focus:outline-none focus:ring-1 focus:ring-primary cursor-pointer"
          >
            {MIN_QUALITY_OPTIONS.map((opt) => (
              <option key={opt.value} value={opt.value} className="bg-card text-foreground">
                {opt.label}
              </option>
            ))}
          </select>
        </div>
        <div className="space-y-1">
          <label htmlFor={`sw-aliases-${mode}`} className="text-[11px] font-medium text-muted-foreground">
            Aliases (comma separated)
          </label>
          <Input
            id={`sw-aliases-${mode}`}
            placeholder="e.g. HeartBeat Tamil, HB S03"
            value={aliasesInput}
            onChange={(e) => {
              setUserEditedAliases(true);
              setAliasesInput(e.target.value);
            }}
            className="h-8 text-xs"
          />
        </div>
      </div>

      {/* Contextual toggles (Notify / Save to Me / Auto FDM / Wait / Search Bots) live ONLY here */}
      <div className="flex flex-wrap items-center justify-between gap-2.5 pt-1.5 border-t border-border/30">
        <div className="flex flex-wrap items-center gap-2 text-xs">
          <button
            type="button"
            onClick={() => setAutoNotify((v) => !v)}
            aria-pressed={autoNotify}
            className={`text-[11px] px-2.5 py-1 rounded-md border inline-flex items-center gap-1.5 cursor-pointer transition-colors ${
              autoNotify
                ? 'border-primary/40 bg-primary/10 text-primary font-medium'
                : 'border-border/60 text-muted-foreground hover:text-foreground'
            }`}
          >
            <Bell className="w-3 h-3" /> Notify
          </button>
          <button
            type="button"
            onClick={() => setAutoSaveMe((v) => !v)}
            aria-pressed={autoSaveMe}
            className={`text-[11px] px-2.5 py-1 rounded-md border inline-flex items-center gap-1.5 cursor-pointer transition-colors ${
              autoSaveMe
                ? 'border-emerald-500/40 bg-emerald-500/15 text-emerald-700 dark:text-emerald-400 font-medium'
                : 'border-border/60 text-muted-foreground hover:text-foreground'
            }`}
          >
            <Bookmark className="w-3 h-3" /> Save to Me
          </button>
          <button
            type="button"
            onClick={() => setAutoDownload((v) => !v)}
            aria-pressed={autoDownload}
            className={`text-[11px] px-2.5 py-1 rounded-md border inline-flex items-center gap-1.5 cursor-pointer transition-colors ${
              autoDownload
                ? 'border-sky-500/40 bg-sky-500/15 text-sky-700 dark:text-sky-400 font-medium'
                : 'border-border/60 text-muted-foreground hover:text-foreground'
            }`}
          >
            <Download className="w-3 h-3" /> Auto FDM
          </button>
          <select
            aria-label="Quality batch wait window"
            value={qualityWaitSecs}
            onChange={(e) => setQualityWaitSecs(Number(e.target.value))}
            className="h-7 rounded-md border border-input bg-background text-foreground px-1.5 text-[11px] cursor-pointer"
          >
            <option value={0}>Instant</option>
            <option value={25}>25s Wait</option>
            <option value={60}>60s Wait</option>
          </select>
        </div>

        <div className="flex items-center gap-1.5 flex-wrap">
          <Button
            type="button"
            variant={showDiscoveryConfig ? 'secondary' : 'outline'}
            size="sm"
            onClick={() => {
              const next = !showDiscoveryConfig;
              setShowDiscoveryConfig(next);
              if (next) void loadDiscoveryConfig(true);
            }}
            className="h-7.5 text-[11px] gap-1 cursor-pointer"
          >
            <Bot className="w-3 h-3" />
            <span>Search Bots</span>
            {selectedBotIds.length > 0 && (
              <Badge variant="secondary" className="text-[9px] h-4 px-1">
                {selectedBotIds.length}
              </Badge>
            )}
          </Button>
          <Button
            type="button"
            variant="outline"
            size="sm"
            onClick={() => setChannelPickerOpen(true)}
            className="h-7.5 text-[11px] gap-1 cursor-pointer"
          >
            <Plus className="w-3 h-3" />
            <span>{sourceChannels.length ? `${sourceChannels.length} Chat(s)` : 'All Chats'}</span>
          </Button>
          <Button type="submit" size="sm" disabled={scanning} className="h-7.5 text-[11px] px-3.5 cursor-pointer">
            {scanning ? 'Saving...' : mode === 'edit' ? 'Save & Scan' : 'Start Watching'}
          </Button>
        </div>
      </div>

      {sourceChannels.length > 0 && (
        <div className="flex flex-wrap gap-1.5">
          {sourceChannels.map((ch) => (
            <span key={ch} className="inline-flex items-center gap-1 text-[10px] px-2 py-0.5 rounded-md bg-muted border border-border font-mono">
              {ch}
              <button
                type="button"
                onClick={() => setSourceChannels((prev) => prev.filter((x) => x !== ch))}
                aria-label={`Remove ${ch}`}
                className="text-muted-foreground hover:text-destructive cursor-pointer"
              >
                <X className="w-2.5 h-2.5" />
              </button>
            </span>
          ))}
        </div>
      )}

      {mode === 'edit' && editingRuleId && (() => {
        const editRule = rules.find((r) => r.id === editingRuleId);
        if (!editRule) return null;
        return (
          <div className="flex flex-wrap items-center justify-between gap-2 pt-2 border-t border-border/30">
            <div className="flex items-center gap-1.5">
              <Button
                type="button"
                size="sm"
                variant="outline"
                disabled={busyActionId !== null}
                onClick={() => void handleToggleRuleField(editRule, 'enabled')}
                className="h-7 px-2.5 text-[11px] gap-1.5 cursor-pointer"
              >
                {editRule.enabled ? (
                  <>
                    <Pause className="w-3 h-3 text-amber-600 dark:text-amber-400" />
                    <span>Pause Watching</span>
                  </>
                ) : (
                  <>
                    <Play className="w-3 h-3 text-emerald-600 dark:text-emerald-400" />
                    <span>Resume Watching</span>
                  </>
                )}
              </Button>
            </div>

            {confirmDeleteRuleId === editRule.id ? (
              <div className="flex items-center gap-1.5">
                <span className="text-[11px] text-destructive font-medium">Stop tracking this show?</span>
                <Button
                  type="button"
                  size="sm"
                  variant="destructive"
                  disabled={busyActionId === `delete_${editRule.id}`}
                  onClick={() => void handleDeleteRule(editRule)}
                  className="h-7 px-2.5 text-[11px] cursor-pointer"
                >
                  Confirm Remove
                </Button>
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  onClick={() => setConfirmDeleteRuleId(null)}
                  className="h-7 px-2 text-[11px] cursor-pointer"
                >
                  Cancel
                </Button>
              </div>
            ) : (
              <Button
                type="button"
                size="sm"
                variant="ghost"
                disabled={busyActionId !== null}
                onClick={() => setConfirmDeleteRuleId(editRule.id)}
                className="h-7 px-2.5 text-[11px] gap-1.5 text-destructive hover:bg-destructive/10 cursor-pointer"
              >
                <Trash2 className="w-3 h-3" />
                <span>Stop Tracking</span>
              </Button>
            )}
          </div>
        );
      })()}

      {renderDiscoveryConfigPanel()}
    </form>
  );

  // Compact / Docked sidebar mode
  if (compact) {
    const compactVisible = showAllCompactDetections ? activeDetections : activeDetections.slice(0, 4);
    return (
      <div className="p-2.5 rounded-xl border border-primary/25 bg-card/70 space-y-2 shrink-0">
        <div className="flex items-center justify-between gap-2">
          <button
            type="button"
            onClick={() => rules.length > 0 && setShowCompactRules((v) => !v)}
            aria-expanded={showCompactRules}
            className={`flex items-center gap-1.5 min-w-0 text-left ${rules.length > 0 ? 'cursor-pointer hover:text-primary' : ''}`}
          >
            <Tv className="w-3.5 h-3.5 text-primary shrink-0" />
            <span className="text-xs font-semibold truncate">Auto Watch Series ({rules.length})</span>
            {rules.length > 0 &&
              (showCompactRules ? (
                <ChevronUp className="w-3 h-3 text-muted-foreground shrink-0" />
              ) : (
                <ChevronDown className="w-3 h-3 text-muted-foreground shrink-0" />
              ))}
            {activeDetections.length > 0 && (
              <Badge variant="default" className="text-[9px] h-4 px-1.5 shrink-0">
                {activeDetections.length} New
              </Badge>
            )}
          </button>
          <div className="flex items-center gap-1 shrink-0">
            <Button
              size="icon"
              variant="ghost"
              onClick={() => handleScanNow()}
              disabled={scanning || rules.length === 0}
              className="h-6 w-6 cursor-pointer"
              title="Scan Telegram now"
              aria-label="Scan tracked series now"
            >
              <RefreshCw className={`w-3 h-3 ${scanning ? 'animate-spin' : ''}`} />
            </Button>
            <Button
              size="icon"
              variant="ghost"
              onClick={() => {
                if (showAddForm || editingRuleId) {
                  resetForm();
                  setShowAddForm(false);
                } else {
                  resetForm();
                  setShowAddForm(true);
                }
              }}
              className="h-6 w-6 cursor-pointer"
              title={showAddForm || editingRuleId ? 'Close form' : 'Track upcoming series'}
              aria-label={showAddForm || editingRuleId ? 'Close form' : 'Track upcoming series'}
            >
              {showAddForm || editingRuleId ? (
                <X className="w-3 h-3 text-primary" />
              ) : (
                <Plus className="w-3 h-3 text-primary" />
              )}
            </Button>
          </div>
        </div>

        {loadError && (
          <div className="p-2 rounded-lg bg-destructive/10 border border-destructive/20 text-destructive text-[11px] flex items-center justify-between gap-2">
            <span className="truncate">{loadError}</span>
            <Button size="sm" variant="outline" onClick={loadState} className="h-6 px-2 text-[10px] shrink-0 cursor-pointer">
              Retry
            </Button>
          </div>
        )}

        {(showAddForm || editingRuleId) && (
          <form onSubmit={handleSaveRule} className="space-y-1.5 pt-1 border-t border-border/40">
            <div className="flex items-center gap-1">
              <Input
                aria-label="Series title"
                placeholder="Show title (e.g. Heart Beat)"
                value={title}
                onChange={(e) => setTitle(e.target.value)}
                className="h-7 text-xs flex-1"
              />
              <Button
                type="button"
                size="icon"
                variant="outline"
                disabled={metaLoading || title.trim().length < 2}
                onClick={() => void fetchShowMetadata(title, !editingRuleId)}
                className="h-7 w-7 shrink-0 cursor-pointer"
                title="Fetch show details"
              >
                {metaLoading ? <Loader2 className="w-3 h-3 animate-spin" /> : <Sparkles className="w-3 h-3" />}
              </Button>
            </div>
            {metaResult && (
              <div className="text-[10px] px-2 py-1 rounded bg-primary/10 text-foreground flex items-center justify-between gap-1">
                <span className="truncate font-medium">{metaResult.title}</span>
                {metaResult.web_status && (
                  <span className="text-[9px] text-muted-foreground shrink-0">{metaResult.web_status}</span>
                )}
              </div>
            )}
            <div className="grid grid-cols-2 gap-1.5">
              <Input
                aria-label="Latest seen season"
                type="number"
                min={0}
                placeholder="Season"
                value={lastSeason}
                onChange={(e) => {
                  setUserEditedCutoff(true);
                  setLastSeason(e.target.value);
                }}
                className="h-7 text-xs"
              />
              <Input
                aria-label="Latest seen episode"
                type="number"
                min={0}
                placeholder="After Ep"
                value={lastEpisode}
                onChange={(e) => {
                  setUserEditedCutoff(true);
                  setLastEpisode(e.target.value);
                }}
                className="h-7 text-xs"
              />
            </div>
            <div className="grid grid-cols-2 gap-1.5">
              <select
                aria-label="Minimum quality"
                value={minQuality}
                onChange={(e) => setMinQuality(Number(e.target.value))}
                className="h-7 rounded-md border border-input bg-background text-foreground px-1.5 text-[11px] cursor-pointer"
              >
                {MIN_QUALITY_OPTIONS.map((opt) => (
                  <option key={opt.value} value={opt.value}>{opt.label}</option>
                ))}
              </select>
              <Button
                type="button"
                variant={showDiscoveryConfig ? 'secondary' : 'outline'}
                size="sm"
                onClick={() => {
                  const next = !showDiscoveryConfig;
                  setShowDiscoveryConfig(next);
                  if (next) void loadDiscoveryConfig(true);
                }}
                className="h-7 text-[10px] gap-1 cursor-pointer"
              >
                <Bot className="w-3 h-3" />
                <span>Search Bots</span>
              </Button>
            </div>
            <div className="flex flex-wrap items-center gap-2 text-[10px] pt-0.5">
              <label className="inline-flex items-center gap-1 cursor-pointer">
                <Checkbox checked={autoNotify} onCheckedChange={(v) => setAutoNotify(Boolean(v))} className="h-3 w-3" />
                <span>Notify</span>
              </label>
              <label className="inline-flex items-center gap-1 cursor-pointer">
                <Checkbox checked={autoSaveMe} onCheckedChange={(v) => setAutoSaveMe(Boolean(v))} className="h-3 w-3" />
                <span>Save Me</span>
              </label>
              <label className="inline-flex items-center gap-1 cursor-pointer">
                <Checkbox checked={autoDownload} onCheckedChange={(v) => setAutoDownload(Boolean(v))} className="h-3 w-3" />
                <span>Auto FDM</span>
              </label>
            </div>
            {renderDiscoveryConfigPanel()}
            <div className="text-[10px] text-primary/90 font-mono px-0.5">
              {formatNextPreview(lastSeason, lastEpisode)}
            </div>
            <Button type="submit" size="sm" disabled={scanning} className="w-full h-7 text-[11px] cursor-pointer">
              {scanning ? 'Saving & Scanning...' : editingRuleId ? 'Update & Scan Now' : 'Track & Scan Now'}
            </Button>
          </form>
        )}

        {showCompactRules && rules.length > 0 && (
          <div className="space-y-1 pt-1 border-t border-border/40 max-h-44 overflow-y-auto scrollbar-thin">
            {rules.map((rule) => (
              <div key={rule.id} className="flex items-center justify-between gap-1.5 px-2 py-1 rounded-md bg-muted/40 text-[11px]">
                <div className="min-w-0 flex-1 flex items-center gap-1.5">
                  <span className={`font-medium truncate ${rule.enabled ? 'text-foreground' : 'text-muted-foreground line-through'}`}>
                    {rule.title}
                  </span>
                  <span className="text-[9px] font-mono text-primary shrink-0">
                    &gt;{formatCutoffBadge(rule.last_season, rule.last_episode)}
                  </span>
                </div>
                <div className="flex items-center gap-0.5 shrink-0">
                  <button
                    type="button"
                    disabled={busyActionId !== null}
                    onClick={() => startEditRule(rule)}
                    aria-label={`Edit ${rule.title}`}
                    className="p-1 text-muted-foreground hover:text-primary cursor-pointer disabled:opacity-50"
                  >
                    <Pencil className="w-3 h-3" />
                  </button>
                  <button
                    type="button"
                    disabled={busyActionId !== null}
                    onClick={() => handleToggleRuleField(rule, 'enabled')}
                    aria-label={rule.enabled ? `Pause ${rule.title}` : `Resume ${rule.title}`}
                    className="p-1 text-muted-foreground hover:text-foreground cursor-pointer disabled:opacity-50"
                  >
                    {rule.enabled ? (
                      <Pause className="w-3 h-3 text-amber-600 dark:text-amber-400" />
                    ) : (
                      <Play className="w-3 h-3 text-emerald-600 dark:text-emerald-400" />
                    )}
                  </button>
                  {confirmDeleteRuleId === rule.id ? (
                    <button
                      type="button"
                      disabled={busyActionId !== null}
                      onClick={() => handleDeleteRule(rule)}
                      className="px-1.5 py-0.5 rounded bg-destructive text-destructive-foreground text-[9px] font-semibold cursor-pointer"
                    >
                      Del
                    </button>
                  ) : (
                    <button
                      type="button"
                      disabled={busyActionId !== null}
                      onClick={() => setConfirmDeleteRuleId(rule.id)}
                      aria-label={`Remove ${rule.title}`}
                      className="p-1 text-muted-foreground hover:text-destructive cursor-pointer disabled:opacity-50"
                    >
                      <Trash2 className="w-3 h-3" />
                    </button>
                  )}
                </div>
              </div>
            ))}
          </div>
        )}

        {compactVisible.map((det) => (
          <div key={det.id} className="p-2 rounded-lg border border-border/50 bg-background/60 space-y-1.5">
            <div className="flex items-center justify-between gap-1">
              <span className="text-[11px] font-semibold truncate">
                {det.series_title} {det.episode_label}
              </span>
              <Badge variant="outline" className="text-[9px] h-4 px-1 shrink-0 border-primary/30 text-primary">
                {det.quality_label}
              </Badge>
            </div>
            <div className="flex flex-wrap items-center gap-1">
              <Button size="sm" variant="default" onClick={() => handlePlay(det)} className="h-6 text-[10px] flex-1 min-w-[46px] cursor-pointer">
                Play
              </Button>
              <Button size="sm" variant="secondary" onClick={() => handleLaunchVlc(det)} className="h-6 text-[10px] px-2 cursor-pointer">
                VLC
              </Button>
              <Button
                size="sm"
                variant="secondary"
                disabled={busyActionId === `${det.id}_download`}
                onClick={() => handleDetectionAction(det, 'download')}
                className="h-6 text-[10px] px-1.5 cursor-pointer"
                title="Send to FDM"
              >
                <Download className="w-2.5 h-2.5" />
              </Button>
              <Button
                size="sm"
                variant="outline"
                disabled={busyActionId === `${det.id}_watched`}
                onClick={() => handleDetectionAction(det, 'watched')}
                className="h-6 text-[10px] px-1.5 text-emerald-700 dark:text-emerald-400 cursor-pointer"
                title="Mark watched"
              >
                <Check className="w-2.5 h-2.5" />
              </Button>
            </div>
          </div>
        ))}
        {activeDetections.length > 4 && (
          <button
            type="button"
            onClick={() => setShowAllCompactDetections((v) => !v)}
            className="w-full text-center text-[10px] text-primary hover:underline py-0.5 cursor-pointer"
          >
            {showAllCompactDetections ? 'Show fewer' : `Show all ${activeDetections.length} episodes`}
          </button>
        )}
      </div>
    );
  }

  // Compute inline scan summary for the single unified header
  const scanSummary = lastScanNotice
    ? {
        scannedChats: lastScanNotice.scannedChats ?? status?.last_scan_stats?.scanned_chats,
        matched: lastScanNotice.matched ?? status?.last_scan_stats?.matched,
        timestamp: lastScanNotice.timestamp,
        reason: lastScanNotice.reason,
        cooldownRemaining: lastScanNotice.cooldownRemaining,
        error: lastScanNotice.error ?? status?.last_scan_stats?.last_error,
      }
    : status?.last_sweep_at || status?.last_scan_stats?.last_error
    ? {
        scannedChats: status?.last_scan_stats?.scanned_chats,
        matched: status?.last_scan_stats?.matched,
        timestamp: status?.last_sweep_at || 0,
        reason: null as string | null,
        cooldownRemaining: undefined as number | undefined,
        error: status?.last_scan_stats?.last_error || null,
      }
    : null;

  return (
    <div className="p-3.5 sm:p-4 rounded-2xl border border-border/60 bg-card/65 backdrop-blur-md shadow-sm flex flex-col gap-3 lg:flex-1 lg:min-h-0 lg:overflow-hidden">
      {/* Unified Single Header Bar */}
      <div className="shrink-0 flex flex-col sm:flex-row items-start sm:items-center justify-between gap-2.5">
        <div className="flex items-center gap-2.5 min-w-0 flex-wrap">
          <div className="w-8 h-8 rounded-lg bg-primary/10 text-primary flex items-center justify-center shrink-0">
            <Tv className="w-4 h-4" />
          </div>
          <h2 className="text-sm font-bold text-foreground tracking-tight">Show Tracker</h2>
          <Badge
            variant="outline"
            className={`text-[10px] h-5 px-1.5 ${
              status?.running
                ? 'bg-emerald-500/10 text-emerald-700 dark:text-emerald-400 border-emerald-500/30'
                : 'bg-muted/50 text-muted-foreground'
            }`}
          >
            {status?.running ? `Auto ${Math.round((status.scan_interval_secs || 300) / 60)}m` : 'Ready'}
          </Badge>
          {snifferHeaderSlot}
          {scanSummary && (
            <span
              className={`text-[10px] font-mono hidden md:inline ${
                scanSummary.reason === 'flood_wait_cooldown' || scanSummary.error
                  ? 'text-amber-700 dark:text-amber-400'
                  : 'text-muted-foreground'
              }`}
              title={scanSummary.error || undefined}
            >
              {scanSummary.reason === 'flood_wait_cooldown'
                ? `Cooldown ${scanSummary.cooldownRemaining || 30}s`
                : scanSummary.error
                ? `Scan err`
                : `${scanSummary.scannedChats ?? 0} chats • ${scanSummary.matched ?? 0} new${scanSummary.timestamp ? ` • ${formatTimeAgo(scanSummary.timestamp)}` : ''}`}
            </span>
          )}
        </div>

        <div className="flex items-center gap-1.5 shrink-0 flex-wrap">
          <Button
            variant="outline"
            size="sm"
            onClick={() => handleScanNow()}
            disabled={scanning || rules.length === 0}
            className="h-8 text-xs gap-1.5 cursor-pointer"
          >
            <RefreshCw className={`w-3.5 h-3.5 ${scanning ? 'animate-spin' : ''}`} />
            <span>{scanning ? 'Scanning...' : 'Scan Now'}</span>
          </Button>
          <Button
            variant={showAddForm ? 'secondary' : 'default'}
            size="sm"
            onClick={() => {
              if (showAddForm) {
                resetForm();
                setShowAddForm(false);
              } else {
                resetForm();
                setShowAddForm(true);
              }
            }}
            className="h-8 text-xs gap-1.5 cursor-pointer"
          >
            {showAddForm ? <X className="w-3.5 h-3.5" /> : <Plus className="w-3.5 h-3.5" />}
            <span>{showAddForm ? 'Close' : 'Track Show'}</span>
          </Button>
        </div>
      </div>

      {/* Collapsible Sniffer Channels & Feed Drawer (injected by SnifferView) */}
      {snifferDrawerSlot}

      {loadError && (
        <div className="shrink-0 p-2.5 rounded-xl bg-destructive/10 border border-destructive/20 text-destructive text-xs flex items-center justify-between gap-2">
          <span className="flex items-center gap-2 min-w-0">
            <AlertCircle className="w-4 h-4 shrink-0" />
            <span className="truncate">{loadError}</span>
          </span>
          <Button size="sm" variant="outline" onClick={loadState} className="h-7 px-2.5 text-xs shrink-0 cursor-pointer">
            Retry
          </Button>
        </div>
      )}

      {/* Add Show Form (only rendered when adding a NEW show) */}
      {showAddForm && !editingRuleId && renderRuleForm('add')}

      {/* Main Split View with strictly separated Active / Watched left-rail tabs */}
      {rules.length === 0 && detections.length === 0 ? (
        <div className="p-6 rounded-xl border border-dashed border-border/70 bg-background/40 text-xs text-muted-foreground text-center space-y-2">
          <Tv className="w-6 h-6 mx-auto text-primary/60" />
          <p className="font-medium text-foreground">No shows tracked yet</p>
          <p>Click &ldquo;Track Show&rdquo; above to search a show, auto-fetch poster &amp; season info, and watch Telegram for new episodes.</p>
        </div>
      ) : (
        <div className="pt-2 border-t border-border/40 flex flex-col lg:flex-1 lg:min-h-0 lg:overflow-hidden">
          <MediaSplitPane
            fillHeight
            leftWidthClassName="lg:w-64 xl:w-72 2xl:w-80"
            leftListClassName="pb-2"
            rightClassName="pb-6"
            resetScrollKey={activeShow?.id ?? 'none'}
            leftHeader={
              <div className="w-full flex items-center justify-between gap-2">
                <span className="text-xs font-semibold text-foreground">
                  Tracked Shows ({allShowGroups.length})
                </span>
                <div className="flex items-center gap-1.5 shrink-0">
                  {totalUnseen > 0 && (
                    <span
                      title={`${totalUnseen} unwatched new episode${totalUnseen === 1 ? '' : 's'}`}
                      aria-label={`${totalUnseen} unwatched new episode${totalUnseen === 1 ? '' : 's'}`}
                      className="inline-flex items-center h-5 px-2 rounded-full border border-emerald-500/70 bg-emerald-500/15 text-emerald-700 dark:text-emerald-300 text-[10px] font-mono shadow-[0_0_12px_rgba(16,185,129,0.4)] shrink-0"
                    >
                      <span className="tabular-nums font-semibold leading-none">
                        {totalUnseen}
                      </span>
                    </span>
                  )}
                  {loading && <span className="text-[10px] text-muted-foreground">Refreshing...</span>}
                </div>
              </div>
            }
            leftItems={(() => {
              const renderShowItem = (show: (typeof allShowGroups)[number], faded: boolean) => {
                const isSelected = activeShow?.id === show.id;
                const seasonCount =
                  show.seasons.length ||
                  (show.rule?.web_seasons
                    ? show.rule.web_seasons
                    : show.rule?.last_season
                    ? Math.max(1, show.rule.last_season)
                    : 1);
                const isEnabled = show.rule?.enabled ?? true;
                const unseenCount =
                  typeof show.rule?.unseen_count === 'number'
                    ? Math.max(0, show.rule.unseen_count)
                    : show.activeCount;
                const hasNew = unseenCount > 0 || Boolean(show.rule?.has_new_episodes);
                const posterSrc = show.rule?.poster_url?.trim() || undefined;
                const thumbSrc =
                  posterSrc ||
                  (show.leadDetection ? getDetectionThumbUrl(show.leadDetection) : undefined);

                return (
                  <MediaCollectionListItem
                    key={show.id}
                    selected={isSelected}
                    highlighted={hasNew}
                    onClick={() => {
                      setSelectedShowId(show.id);
                      setSelectedRuleFilter(show.rule?.id ?? null);
                    }}
                    title={show.title}
                    titleAttr={show.title}
                    thumbUrl={thumbSrc}
                    fallback={
                      <span className="text-[11px] font-bold tracking-tight text-primary/80 select-none">
                        {getSeriesInitials(show.title)}
                      </span>
                    }
                    metaParts={[
                      `${seasonCount}S`,
                      faded
                        ? show.watchedCount > 0
                          ? `${show.watchedCount} Watched`
                          : '0 New'
                        : `${show.activeCount} ${show.activeCount === 1 ? 'EP' : 'EPs'}`,
                      ...(show.rule?.web_status ? [show.rule.web_status] : []),
                    ]}
                    accentDate={show.latestDateFormatted || null}
                    statusIndicator={
                      hasNew && unseenCount > 0 ? (
                        <span
                          title={`${unseenCount} unwatched new episode${unseenCount === 1 ? '' : 's'}`}
                          aria-label={`${unseenCount} unwatched new episode${unseenCount === 1 ? '' : 's'}`}
                          className="px-1.5 h-4 min-w-4 rounded-full bg-emerald-500/20 border border-emerald-500/50 text-[9px] font-mono font-bold tabular-nums leading-none inline-flex items-center justify-center shrink-0 text-emerald-700 dark:text-emerald-300"
                        >
                          {unseenCount}
                        </span>
                      ) : show.rule && !isEnabled ? (
                        <span
                          title="Paused"
                          aria-label="Paused"
                          className="w-2 h-2 rounded-full shrink-0 bg-amber-500/75"
                        />
                      ) : undefined
                    }
                    className={
                      faded && !hasNew
                        ? 'opacity-65 hover:opacity-100'
                        : !isEnabled && !hasNew
                        ? 'opacity-70'
                        : undefined
                    }
                  />
                );
              };

              const nodes: React.ReactNode[] = activeShowGroups.map((show) =>
                renderShowItem(show, false)
              );
              if (activeShowGroups.length > 0 && caughtUpShowGroups.length > 0) {
                nodes.push(
                  <div key="caught-up-divider" className="my-1.5 border-t border-border/50" />
                );
              }
              for (const show of caughtUpShowGroups) {
                nodes.push(renderShowItem(show, true));
              }
              return nodes;
            })()}
            rightContent={
              activeShow ? (() => {
                const currentSeasonNum = activeSeasons[activeShow.id] ?? activeShow.seasons[0]?.seasonNumber ?? 1;
                const currentSeason =
                  activeShow.seasons.find((s) => s.seasonNumber === currentSeasonNum) || activeShow.seasons[0] || null;
                const activeRule = activeShow.rule;
                const endedSeasons = new Set<number>(activeRule?.ended_seasons || []);
                const currentSeasonEnded = currentSeason ? endedSeasons.has(currentSeason.seasonNumber) : false;
                const fetchedS = activeRule ? (activeRule.fetched_season ?? activeRule.last_season) : 0;
                const fetchedE = activeRule ? (activeRule.fetched_episode ?? activeRule.last_episode) : 0;
                const hasAdvancedCursor = Boolean(
                  activeRule &&
                    (fetchedS > activeRule.last_season ||
                      (fetchedS === activeRule.last_season && fetchedE > activeRule.last_episode))
                );
                const heroPosterUrl = activeRule?.poster_url?.trim() || undefined;
                const heroFallbackThumb = activeShow.leadDetection
                  ? getDetectionThumbUrl(activeShow.leadDetection)
                  : undefined;
                const heroThumb = heroPosterUrl || heroFallbackThumb;

                return (
                  <div className="space-y-3.5">
                    {/* Show Header — clean, crisp, NO permanent toggle clutter */}
                    <div className="pb-3 border-b border-border/40 space-y-2">
                      <div className="flex flex-col sm:flex-row items-start sm:items-center justify-between gap-3">
                        <div className="flex items-center gap-3 min-w-0">
                          <div className="relative w-12 h-16 rounded-lg overflow-hidden bg-zinc-950 border border-border/60 shrink-0 flex items-center justify-center">
                            <span className="text-sm font-bold tracking-tight text-primary/80 select-none z-0">
                              {getSeriesInitials(activeShow.title)}
                            </span>
                            {heroThumb && (
                              <img
                                key={`${activeShow.id}_${heroThumb}`}
                                src={heroThumb}
                                alt=""
                                aria-hidden="true"
                                className="absolute inset-0 z-[1] w-full h-full object-cover"
                                onError={(e) => {
                                  const img = e.currentTarget as HTMLImageElement;
                                  if (
                                    heroFallbackThumb &&
                                    !img.dataset.fallbackTried &&
                                    img.src !== heroFallbackThumb
                                  ) {
                                    img.dataset.fallbackTried = '1';
                                    img.src = heroFallbackThumb;
                                    return;
                                  }
                                  img.style.display = 'none';
                                }}
                              />
                            )}
                          </div>
                          <div className="min-w-0 space-y-1">
                            <div className="flex items-center gap-1.5 flex-wrap">
                              <h3 className="text-sm sm:text-base font-bold text-foreground truncate">
                                {activeShow.title}
                              </h3>
                              {activeRule?.web_status && (
                                <Badge variant="outline" className={`text-[9px] h-4 px-1.5 ${getWebStatusBadgeClass(activeRule.web_status)}`}>
                                  {activeRule.web_status}
                                </Badge>
                              )}
                              {activeRule && (
                                <Badge
                                  variant="outline"
                                  className={`text-[9px] h-4 px-1.5 font-medium ${
                                    activeRule.enabled
                                      ? 'border-emerald-500/35 text-emerald-700 dark:text-emerald-400 bg-emerald-500/10'
                                      : 'border-amber-500/35 text-amber-700 dark:text-amber-400 bg-amber-500/10'
                                  }`}
                                >
                                  {activeRule.enabled ? 'Watching' : 'Paused'}
                                </Badge>
                              )}
                            </div>
                            <div className="flex items-center gap-2 text-[11px] text-muted-foreground flex-wrap font-mono">
                              <Badge variant="outline" className="text-[10px] h-4.5 px-1.5 border-primary/30 text-primary font-semibold">
                                {activeShow.activeCount} Unwatched
                              </Badge>
                              {activeShow.watchedCount > 0 && (
                                <span className="text-[10px] text-muted-foreground">
                                  • {activeShow.watchedCount} Watched
                                </span>
                              )}
                              {activeRule?.language && (
                                <span className="font-sans">{activeRule.language}</span>
                              )}
                              {activeShow.totalBytes > 0 && <span>• {formatBytes(activeShow.totalBytes)}</span>}
                              {activeShow.latestDateFormatted && (
                                <span className="inline-flex items-center gap-1 text-primary">
                                  <Calendar className="w-3 h-3" />
                                  {activeShow.latestDateFormatted}
                                </span>
                              )}
                              {activeRule && (
                                <Badge variant="secondary" className="text-[10px] h-4.5 px-1.5 font-mono">
                                  &gt; {formatCutoffBadge(activeRule.last_season, activeRule.last_episode)}
                                </Badge>
                              )}
                              {hasAdvancedCursor && (
                                <Badge variant="outline" className="text-[9px] font-mono px-1.5 h-4.5 border-emerald-500/35 text-emerald-700 dark:text-emerald-400">
                                  Found {formatCutoffBadge(fetchedS, fetchedE)}
                                </Badge>
                              )}
                            </div>
                            {activeRule?.overview && (
                              <p className="text-[11px] text-muted-foreground line-clamp-1 max-w-2xl">
                                {activeRule.overview}
                              </p>
                            )}
                          </div>
                        </div>

                        <div className="flex items-center gap-1.5 flex-nowrap shrink-0">
                          {activeRule && (
                            <>
                              <Button
                                size="sm"
                                variant="outline"
                                disabled={discoveringRuleId !== null}
                                onClick={() => void handleRunDiscovery(activeRule.id, activeShow.title)}
                                className="h-8 px-2.5 text-xs gap-1.5 font-medium cursor-pointer whitespace-nowrap"
                                title="Query configured search bots and auto-join matching chats"
                              >
                                <Search className={`w-3.5 h-3.5 shrink-0 ${discoveringRuleId === activeRule.id ? 'animate-pulse' : ''}`} />
                                <span>{discoveringRuleId === activeRule.id ? 'Discovering...' : 'Discover'}</span>
                              </Button>
                              <Button
                                size="sm"
                                variant="default"
                                disabled={scanning}
                                onClick={() => handleScanNow(activeRule.id)}
                                className="h-8 px-2.5 text-xs gap-1.5 font-medium cursor-pointer whitespace-nowrap"
                              >
                                <RefreshCw className={`w-3.5 h-3.5 shrink-0 ${scanning ? 'animate-spin' : ''}`} />
                                <span>Check Now</span>
                              </Button>
                              {activeShow.activeCount > 0 && (
                                <Button
                                  size="sm"
                                  variant="outline"
                                  disabled={autoPlaylistLaunching || busyActionId !== null}
                                  onClick={() => void handleLaunchAutoPlaylist()}
                                  className="h-8 px-2.5 text-xs gap-1.5 font-medium cursor-pointer whitespace-nowrap"
                                  title="Queue all unwatched episodes of current season to VLC"
                                >
                                  <Play className={`w-3 h-3 shrink-0 ${autoPlaylistLaunching ? 'animate-pulse' : ''}`} />
                                  <span>Auto Playlist</span>
                                </Button>
                              )}
                              <Button
                                size="sm"
                                variant={editingRuleId === activeRule.id ? 'secondary' : 'outline'}
                                onClick={() => startEditRule(activeRule)}
                                disabled={busyActionId !== null}
                                className="h-8 px-2.5 text-xs gap-1.5 font-medium cursor-pointer whitespace-nowrap"
                                title="Edit settings, toggles, pause/resume, delete, aliases & search bots"
                                aria-label={`Edit ${activeRule.title}`}
                              >
                                <Pencil className="w-3.5 h-3.5 shrink-0" />
                                <span>Edit</span>
                              </Button>
                            </>
                          )}
                        </div>
                      </div>

                      {/* Anchored Inline Edit Drawer directly under the selected show header */}
                      {activeRule && editingRuleId === activeRule.id && renderRuleForm('edit')}

                      {/* Discovery status strip (shown when non-idle) */}
                      {activeRule && (() => {
                        const dStatus = discoveryStatuses[activeRule.id];
                        if (!dStatus || (dStatus.status === 'idle' && !dStatus.last_discovered_at && !(dStatus.logs && dStatus.logs.length))) {
                          return null;
                        }
                        const statusLabel = dStatus.status || 'idle';
                        const isRunning = statusLabel === 'running';
                        const logs = dStatus.logs || [];
                        return (
                          <div className="pt-1.5 border-t border-border/30 space-y-1.5">
                            <div className="flex flex-wrap items-center justify-between gap-2 text-[11px]">
                              <div className="flex flex-wrap items-center gap-1.5">
                                <Bot className="w-3 h-3 text-primary shrink-0" />
                                <Badge
                                  variant="outline"
                                  className={`text-[9px] h-4 px-1.5 capitalize ${
                                    isRunning
                                      ? 'border-sky-500/40 bg-sky-500/10 text-sky-700 dark:text-sky-400'
                                      : dStatus.last_error
                                      ? 'border-destructive/40 bg-destructive/10 text-destructive'
                                      : statusLabel === 'completed'
                                      ? 'border-emerald-500/35 bg-emerald-500/10 text-emerald-700 dark:text-emerald-400'
                                      : 'border-border/60 text-muted-foreground'
                                  }`}
                                >
                                  {statusLabel}
                                </Badge>
                                <span className="font-mono text-muted-foreground">
                                  Joined {dStatus.joined_count ?? 0}/3
                                </span>
                                {dStatus.met_target_quality && (
                                  <Badge variant="outline" className="text-[9px] h-4 px-1.5 border-emerald-500/35 text-emerald-700 dark:text-emerald-400 bg-emerald-500/10">
                                    Target quality met
                                  </Badge>
                                )}
                                {dStatus.last_discovered_at ? (
                                  <span className="text-muted-foreground font-mono">
                                    • {formatTimeAgo(dStatus.last_discovered_at)}
                                  </span>
                                ) : null}
                                {dStatus.last_error && (
                                  <span className="text-destructive truncate max-w-[260px]" title={dStatus.last_error}>
                                    • {dStatus.last_error}
                                  </span>
                                )}
                              </div>
                              <div className="flex items-center gap-2 shrink-0">
                                <button
                                  type="button"
                                  onClick={() => void Promise.all([loadDiscoveryStatus(activeRule.id), loadState()])}
                                  className="text-[10px] text-muted-foreground hover:text-foreground cursor-pointer"
                                >
                                  Refresh
                                </button>
                                {logs.length > 0 && (
                                  <button
                                    type="button"
                                    onClick={() => setShowDiscoveryLogs((v) => !v)}
                                    className="text-[10px] text-primary hover:underline cursor-pointer"
                                  >
                                    {showDiscoveryLogs ? 'Hide log' : `Log (${logs.length})`}
                                  </button>
                                )}
                              </div>
                            </div>
                            {showDiscoveryLogs && logs.length > 0 && (
                              <div className="max-h-24 overflow-y-auto rounded-lg border border-border/40 bg-background/60 p-2 space-y-1 text-[10px] font-mono text-muted-foreground">
                                {logs.map((entry, idx) => (
                                  <div key={entry.id ?? idx} className="flex items-start gap-2">
                                    {entry.created_at ? (
                                      <span className="shrink-0 opacity-60">{formatTimeAgo(entry.created_at)}</span>
                                    ) : null}
                                    <span className="break-words">{entry.message}</span>
                                  </div>
                                ))}
                              </div>
                            )}
                          </div>
                        );
                      })()}
                    </div>

                    {/* Season Tabs + Per-Season Actions (Mark Season Watched / End Season) */}
                    {activeShow.seasons.length > 0 && (
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <div className="flex items-center gap-1.5 overflow-x-auto pb-0.5 scrollbar-none">
                          {activeShow.seasons.map((season) => {
                            const isActive = season.seasonNumber === currentSeason?.seasonNumber;
                            const isSeasonEnded = endedSeasons.has(season.seasonNumber);
                            return (
                              <button
                                type="button"
                                key={season.seasonNumber}
                                onClick={() => setActiveSeasons((prev) => ({ ...prev, [activeShow.id]: season.seasonNumber }))}
                                className={`text-xs px-3 py-1.5 rounded-lg transition-all cursor-pointer flex items-center gap-1.5 font-medium shrink-0 ${
                                  isActive
                                    ? 'bg-primary text-primary-foreground font-semibold shadow-xs'
                                    : 'bg-muted/40 text-muted-foreground hover:bg-muted hover:text-foreground'
                                }`}
                              >
                                <span>{season.seasonLabel}</span>
                                <span
                                  className={`text-[10px] font-mono px-1 rounded shrink-0 ${
                                    isActive ? 'bg-primary-foreground/15 text-primary-foreground' : 'bg-muted text-muted-foreground'
                                  }`}
                                >
                                  {season.episodes.length} {season.episodes.length === 1 ? 'EP' : 'EPs'}
                                </span>
                                {isSeasonEnded && (
                                  <span
                                    className={`text-[9px] font-semibold uppercase px-1 rounded ${
                                      isActive ? 'bg-rose-500/80 text-white' : 'bg-rose-500/15 text-rose-700 dark:text-rose-400'
                                    }`}
                                  >
                                    Ended
                                  </span>
                                )}
                              </button>
                            );
                          })}
                        </div>

                        {activeRule && currentSeason && (
                          <div className="flex items-center gap-1.5 shrink-0">
                            {currentSeason.unwatchedEpisodes.length > 0 && (
                              <Button
                                size="sm"
                                variant="secondary"
                                disabled={busyActionId !== null}
                                onClick={() =>
                                  void handleMarkSeasonWatched(
                                    activeRule.id,
                                    currentSeason.seasonNumber,
                                    currentSeason.seasonLabel
                                  )
                                }
                                className="h-7 px-2.5 text-[11px] gap-1 cursor-pointer text-emerald-700 dark:text-emerald-400"
                                title={`Mark all episodes in ${currentSeason.seasonLabel} watched`}
                              >
                                <CheckCheck className="w-3 h-3" />
                                <span>Mark {currentSeason.seasonLabel} Watched</span>
                              </Button>
                            )}
                            <Button
                              size="sm"
                              variant="outline"
                              disabled={busyActionId !== null}
                              onClick={() =>
                                void handleToggleSeasonEnded(
                                  activeRule.id,
                                  currentSeason.seasonNumber,
                                  currentSeason.seasonLabel,
                                  currentSeasonEnded
                                )
                              }
                              className={`h-7 px-2.5 text-[11px] gap-1 cursor-pointer ${
                                currentSeasonEnded
                                  ? 'text-emerald-700 dark:text-emerald-400 border-emerald-500/35'
                                  : 'text-rose-700 dark:text-rose-400 border-rose-500/35'
                              }`}
                              title={
                                currentSeasonEnded
                                  ? `Reopen ${currentSeason.seasonLabel}`
                                  : `End ${currentSeason.seasonLabel} (stop searching for more episodes in it)`
                              }
                            >
                              {currentSeasonEnded ? (
                                <>
                                  <RotateCcw className="w-3 h-3" />
                                  <span>Reopen Season</span>
                                </>
                              ) : (
                                <>
                                  <Ban className="w-3 h-3" />
                                  <span>End Season</span>
                                </>
                              )}
                            </Button>
                            {activeShow.seasons.length > 1 && activeShow.activeCount > currentSeason.unwatchedEpisodes.length && (
                              <Button
                                size="sm"
                                variant="ghost"
                                disabled={busyActionId !== null}
                                onClick={() => void handleMarkRuleWatched(activeRule.id, activeShow.title)}
                                className="h-7 px-2 text-[11px] text-muted-foreground hover:text-foreground cursor-pointer"
                                title="Mark all seasons watched"
                              >
                                All Watched
                              </Button>
                            )}
                          </div>
                        )}
                      </div>
                    )}

                    {/* Episode Grid — unwatched on top, lightly faded watched below a single horizontal divider */}
                    {currentSeason ? (() => {
                      const renderEpisodeCards = (episodeList: TrackedEpisodeRelease[], faded = false) => {
                        const slotMap = new Map<string, TrackedEpisodeRelease[]>();
                        for (const ep of episodeList) {
                          const slotKey = getEpisodeSlotKey(activeShow.id, ep);
                          const arr = slotMap.get(slotKey);
                          if (arr) arr.push(ep);
                          else slotMap.set(slotKey, [ep]);
                        }
                        return Array.from(slotMap.entries()).map(([slotKey, slotEpisodes]) => {
                          const sortedVariants = buildEpisodeVariants(slotEpisodes);
                          const selectedId = selectedVariantBySlot[slotKey];
                          const canonicalDet = slotEpisodes[0];
                          const activeVariant = findActiveVariant(
                            canonicalDet,
                            sortedVariants,
                            selectedId
                          );
                          const det = applyVariantToDetection(canonicalDet, activeVariant);
                          const hasMultipleQualities = sortedVariants.length > 1;
                          const shortQuality = getShortQualityLabel(det.quality_label, det.quality_score);

                          const dateFormatted = formatMediaDate(det.posted_at || det.detected_at || det.updated_at);
                          const isWatched = det.status === 'watched';
                          const statusLabel = isWatched
                            ? 'Watched'
                            : det.auto_downloaded
                            ? 'FDM Sent'
                            : det.saved_to_me
                            ? 'Saved'
                            : det.status === 'upgraded'
                            ? 'Upgraded'
                            : 'New';

                          const episodePill = formatSnifferEpisodePill(det);
                          const titleAttr = dateFormatted ? `${det.filename} • ${dateFormatted}` : det.filename;
                          const cardProg = getWatchProgress(det.chat_id, det.message_id);
                          const cardPct = cardProg
                            ? cardProg.percent !== undefined
                              ? cardProg.percent
                              : cardProg.progress_percent !== undefined
                              ? Math.round(cardProg.progress_percent)
                              : 0
                            : isWatched
                            ? 100
                            : 0;
                          const cardProgressTitle =
                            cardPct > 0
                              ? `Watched: ${cardPct}%${cardProg?.last_chunk_index ? ` • Chunk #${cardProg.last_chunk_index}` : ''}`
                              : undefined;

                          const isStreamingNow = isCurrentlyStreaming(det.chat_id, det.message_id);

                          return (
                            <CinemaMediaCard
                              key={slotKey}
                              density="dense"
                              tone={isWatched ? 'muted' : det.status === 'upgraded' ? 'upgraded' : 'default'}
                              className={
                                [
                                  faded && !isStreamingNow ? 'opacity-60 hover:opacity-90 transition-opacity' : '',
                                  isStreamingNow
                                    ? 'border-sky-500/70 ring-2 ring-sky-500/50 shadow-[0_0_20px_rgba(14,165,233,0.22)]'
                                    : '',
                                ]
                                  .filter(Boolean)
                                  .join(' ') || undefined
                              }
                              thumbUrl={getDetectionThumbUrl(det)}
                              thumbAriaLabel={
                                defaultPlayerPref === 'vlc'
                                  ? `Play ${det.series_title} ${det.episode_label} in VLC`
                                  : `Preview ${det.series_title} ${det.episode_label}`
                              }
                              onThumbClick={() => handlePlay(det)}
                              progressPercent={cardPct}
                              progressTitle={cardProgressTitle}
                              hoverOverlay={
                                isStreamingNow ? (
                                  <div className="absolute inset-0 z-30 bg-black/55 backdrop-blur-[3px] flex flex-col items-center justify-center p-2 pointer-events-none">
                                    <div className="inline-flex items-center gap-1.5 px-2.5 py-1 rounded-full bg-zinc-950/85 border border-sky-400/50 text-sky-100 text-[11px] font-semibold shadow-[0_0_16px_rgba(14,165,233,0.45)]">
                                      <span className="w-2 h-2 rounded-full bg-emerald-400 animate-pulse shrink-0" />
                                      <span>Currently Streaming</span>
                                    </div>
                                  </div>
                                ) : undefined
                              }
                              topLeftBadges={
                                <>
                                  {det.quality_label &&
                                    (hasMultipleQualities ? (
                                      <DropdownMenu>
                                        <DropdownMenuTrigger asChild>
                                          <button
                                            type="button"
                                            onPointerDown={(e) => e.stopPropagation()}
                                            onKeyDown={(e) => e.stopPropagation()}
                                            onClick={(e) => e.stopPropagation()}
                                            className="bg-emerald-600 hover:bg-emerald-500 text-white text-[10px] font-extrabold uppercase tracking-wider px-1.5 py-0.5 rounded shadow-xs inline-flex items-center gap-0.5 cursor-pointer"
                                            title={`${det.quality_label} — click to switch quality (${sortedVariants.length} options)`}
                                          >
                                            <span>{shortQuality}{det.previous_quality_label ? '↑' : ''}</span>
                                            <ChevronDown className="w-2.5 h-2.5" />
                                          </button>
                                        </DropdownMenuTrigger>
                                        <DropdownMenuContent
                                          align="start"
                                          className="w-56 bg-card border-border shadow-md"
                                          onPointerDown={(e) => e.stopPropagation()}
                                          onKeyDown={(e) => e.stopPropagation()}
                                          onClick={(e) => e.stopPropagation()}
                                        >
                                          {sortedVariants.map((variant) => {
                                            const vShort = getShortQualityLabel(variant.quality_label, variant.quality_score);
                                            const vLabel =
                                              variant.quality_label &&
                                              variant.quality_label.toLowerCase() !== vShort.toLowerCase()
                                                ? `${vShort} • ${variant.quality_label}`
                                                : vShort;
                                            const isPicked =
                                              String(variant.chat_id) === String(det.chat_id) &&
                                              variant.message_id === det.message_id;
                                            return (
                                              <DropdownMenuItem
                                                key={variant.id}
                                                onSelect={() =>
                                                  void handleSelectVariant(slotKey, canonicalDet, variant)
                                                }
                                                className="cursor-pointer justify-between text-xs py-1.5 gap-2"
                                              >
                                                <span className="truncate font-medium">
                                                  {vLabel}
                                                </span>
                                                <span className="font-mono text-[10px] text-muted-foreground shrink-0">
                                                  {isPicked ? '✓' : formatBytes(variant.file_size)}
                                                </span>
                                              </DropdownMenuItem>
                                            );
                                          })}
                                        </DropdownMenuContent>
                                      </DropdownMenu>
                                    ) : (
                                      <span
                                        className="bg-emerald-600 text-white text-[10px] font-extrabold uppercase tracking-wider px-1.5 py-0.5 rounded shadow-xs"
                                        title={
                                          det.previous_quality_label
                                            ? `${det.quality_label} (Upgraded from ${det.previous_quality_label})`
                                            : det.quality_label
                                        }
                                      >
                                        {shortQuality}
                                        {det.previous_quality_label ? ' ↑' : ''}
                                      </span>
                                    ))}
                                </>
                              }
                              topRightBadges={
                                episodePill ? (
                                  <span className="shrink-0 bg-primary text-primary-foreground text-[10px] font-mono font-bold uppercase px-1.5 py-0.5 rounded shadow-xs">
                                    {episodePill}
                                  </span>
                                ) : undefined
                              }
                              bottomLeftBadge={
                                <span className="font-mono text-[10px] text-zinc-300 font-medium bg-black/75 px-1.5 py-0.5 rounded border border-white/10">
                                  {formatBytes(det.file_size)}
                                </span>
                              }
                              bottomRightBadge={
                                <span
                                  className={`text-[10px] px-1.5 py-0.5 rounded-md font-mono font-medium border ${
                                    isWatched
                                      ? 'bg-emerald-600/90 text-white border-emerald-400/50'
                                      : 'bg-black/80 text-white border-white/10'
                                  }`}
                                >
                                  {statusLabel}
                                </span>
                              }
                              title={det.clean_name || det.filename}
                              titleAttr={titleAttr}
                              onTitleClick={() => handlePlay(det)}
                              actions={
                                <>
                                  {defaultPlayerPref === 'vlc' ? (
                                    <Button
                                      size="sm"
                                      variant="secondary"
                                      onClick={() => handlePlay(det, true)}
                                      aria-label={`Open ${det.series_title} ${det.episode_label} in Browser Preview`}
                                      title="Open in Browser Preview"
                                      className="h-7 px-2 text-[11px] font-medium gap-1 cursor-pointer text-primary hover:bg-primary/10 shrink-0 whitespace-nowrap"
                                    >
                                      <Play className="w-3 h-3 shrink-0" />
                                      <span>Preview</span>
                                    </Button>
                                  ) : (
                                    <Button
                                      size="sm"
                                      variant="secondary"
                                      onClick={() => void handleLaunchVlc(det)}
                                      aria-label={`Play ${det.series_title} ${det.episode_label} in desktop VLC`}
                                      title="Play in Desktop VLC"
                                      className="h-7 px-2 text-[11px] font-medium gap-1 cursor-pointer text-orange-700 dark:text-orange-400 hover:bg-orange-500/10 shrink-0 whitespace-nowrap"
                                    >
                                      <Play className="w-3 h-3 shrink-0" />
                                      <span>VLC</span>
                                    </Button>
                                  )}
                                  {isWatched ? (
                                    <Button
                                      size="sm"
                                      variant="outline"
                                      disabled={busyActionId === `${det.id}_unwatch`}
                                      onClick={() => void handleDetectionAction(det, 'unwatch')}
                                      className="h-7 px-2 text-[11px] gap-1 shrink-0 cursor-pointer ml-auto"
                                      title="Mark unwatched again"
                                    >
                                      <Undo2 className="w-3 h-3" />
                                      <span>Undo</span>
                                    </Button>
                                  ) : (
                                    <div className="flex items-center gap-0.5 ml-auto shrink-0">
                                      <Button
                                        size="icon"
                                        variant="secondary"
                                        disabled={busyActionId === `${det.id}_download`}
                                        onClick={() => handleDetectionAction(det, 'download')}
                                        aria-label={`Send ${det.series_title} ${det.episode_label} to FDM Downloader`}
                                        title="Send to FDM Downloader"
                                        className="h-6.5 w-6.5 shrink-0 cursor-pointer text-emerald-700 dark:text-emerald-400 hover:bg-emerald-500/10"
                                      >
                                        <ExternalLink className="w-3 h-3" />
                                      </Button>
                                      <Button
                                        size="icon"
                                        variant="secondary"
                                        asChild
                                        title="Direct File Download"
                                        className="h-6.5 w-6.5 shrink-0 cursor-pointer text-sky-700 dark:text-sky-400 hover:bg-sky-500/10"
                                      >
                                        <a
                                          href={det.download_url}
                                          download={det.filename}
                                          aria-label={`Download ${det.series_title} ${det.episode_label}`}
                                        >
                                          <Download className="w-3 h-3" />
                                        </a>
                                      </Button>
                                      <Button
                                        size="icon"
                                        variant="secondary"
                                        disabled={busyActionId === `${det.id}_watched`}
                                        onClick={() => handleDetectionAction(det, 'watched')}
                                        className="h-6.5 w-6.5 text-emerald-700 dark:text-emerald-400 hover:bg-emerald-500/10 cursor-pointer shrink-0"
                                        title="Mark watched"
                                        aria-label={`Mark ${det.series_title} ${det.episode_label} watched`}
                                      >
                                        <Check className="w-3 h-3" />
                                      </Button>
                                    </div>
                                  )}
                                  <DropdownMenu>
                                    <DropdownMenuTrigger asChild>
                                      <Button
                                        size="icon"
                                        variant="ghost"
                                        aria-label={`More options for ${det.series_title} ${det.episode_label}`}
                                        className="h-6.5 w-6 shrink-0 text-muted-foreground hover:text-foreground hover:bg-muted/60 cursor-pointer"
                                      >
                                        <MoreVertical className="w-3.5 h-3.5" />
                                      </Button>
                                    </DropdownMenuTrigger>
                                    <DropdownMenuContent align="end" className="w-48 bg-card border-border shadow-md">
                                      {defaultPlayerPref === 'vlc' ? (
                                        <DropdownMenuItem
                                          onClick={() => void handleLaunchVlc(det)}
                                          className="cursor-pointer gap-2 py-2 text-xs"
                                        >
                                          <Play className="w-3.5 h-3.5 text-orange-600 dark:text-orange-400 shrink-0" />
                                          <span>Play in VLC</span>
                                        </DropdownMenuItem>
                                      ) : (
                                        <DropdownMenuItem
                                          onClick={() => handlePlay(det, true)}
                                          className="cursor-pointer gap-2 py-2 text-xs"
                                        >
                                          <Play className="w-3.5 h-3.5 text-primary shrink-0" />
                                          <span>Preview in Browser</span>
                                        </DropdownMenuItem>
                                      )}
                                      {!det.saved_to_me && !isWatched && (
                                        <DropdownMenuItem
                                          disabled={busyActionId === `${det.id}_save_me`}
                                          onClick={() => handleDetectionAction(det, 'save_me')}
                                          className="cursor-pointer gap-2 py-2 text-xs"
                                        >
                                          <Bookmark className="w-3.5 h-3.5 text-primary shrink-0" />
                                          <span>Save to Saved Messages</span>
                                        </DropdownMenuItem>
                                      )}
                                      <DropdownMenuItem
                                        disabled={busyActionId !== null}
                                        onClick={() => handleDismissDetection(det)}
                                        className="cursor-pointer gap-2 py-2 text-xs text-destructive focus:text-destructive"
                                      >
                                        <Trash2 className="w-3.5 h-3.5 shrink-0" />
                                        <span>Dismiss</span>
                                      </DropdownMenuItem>
                                    </DropdownMenuContent>
                                  </DropdownMenu>
                                </>
                              }
                            />
                          );
                        });
                      };

                      return (
                        <div className="space-y-4">
                          {currentSeason.unwatchedEpisodes.length > 0 && (
                            <MediaCardGrid className="cinema-cross-date-grid pt-1">
                              {renderEpisodeCards(currentSeason.unwatchedEpisodes, false)}
                            </MediaCardGrid>
                          )}

                          {currentSeason.watchedEpisodes.length > 0 && (
                            <div className="space-y-3">
                              <div className="flex items-center justify-between gap-2 pt-2 border-t border-border/50">
                                <span className="text-[11px] font-medium text-muted-foreground tracking-wide">
                                  Watched ({currentSeason.watchedEpisodes.length})
                                </span>
                                <Button
                                  size="sm"
                                  variant="ghost"
                                  disabled={busyActionId !== null}
                                  onClick={() => void handleClearWatched(activeRule?.id)}
                                  className="h-6 px-2 text-[10px] text-muted-foreground hover:text-destructive cursor-pointer gap-1"
                                >
                                  <Trash2 className="w-3 h-3" />
                                  <span>Clear Watched</span>
                                </Button>
                              </div>
                              <MediaCardGrid className="cinema-cross-date-grid">
                                {renderEpisodeCards(currentSeason.watchedEpisodes, true)}
                              </MediaCardGrid>
                            </div>
                          )}
                        </div>
                      );
                    })() : (
                      <div className="p-8 text-center rounded-xl border border-dashed border-border/70 bg-background/40 space-y-2.5">
                        <div className="w-10 h-10 rounded-full bg-primary/10 text-primary flex items-center justify-center mx-auto">
                          <Tv className="w-5 h-5" />
                        </div>
                        <p className="text-xs font-medium text-foreground">
                          No episodes fetched yet for {activeShow.title}
                        </p>
                        <p className="text-[11px] text-muted-foreground max-w-md mx-auto">
                          {activeRule
                            ? `Watching Telegram for episodes strictly after ${formatCutoffBadge(activeRule.last_season, activeRule.last_episode)}.`
                            : 'Watched episodes appear below active episodes inside each season.'}
                        </p>
                        {activeRule && (
                          <div className="flex items-center justify-center gap-2">
                            <Button
                              size="sm"
                              variant="outline"
                              disabled={scanning}
                              onClick={() => handleScanNow(activeRule.id)}
                              className="h-7 text-xs gap-1.5 cursor-pointer"
                            >
                              <RefreshCw className={`w-3 h-3 ${scanning ? 'animate-spin' : ''}`} />
                              <span>Check Now</span>
                            </Button>
                          </div>
                        )}
                      </div>
                    )}
                  </div>
                );
              })() : null
            }
          />
        </div>
      )}

      <ChatPickerModal
        open={isChannelPickerOpen}
        onOpenChange={setChannelPickerOpen}
        onSelect={handlePickChat}
      />

      {!onPlayVideo && (
        <VideoPlayerModal
          video={previewVideo}
          open={Boolean(previewVideo)}
          onOpenChange={(open) => !open && setPreviewVideo(null)}
        />
      )}
    </div>
  );
};
