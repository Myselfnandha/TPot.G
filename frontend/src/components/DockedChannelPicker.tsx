import React, { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import type { ChatItem, CinemaVideo, ForumTopicItem } from '@/types';
import { api } from '@/services/api';
import { useApp } from '@/context/AppContext';
import type { TelegramTargetInfo } from '@/lib/linkUtils';
import { chatSyncStore, useSyncedDialogs } from '@/services/chatSyncStore';
import { useMediaQuery } from '@/lib/useMediaQuery';
import { readStorage, writeStorage } from '@/lib/clipboard';
import { DockedTelegramChat } from '@/components/DockedTelegramChat';
import { ErrorBoundary } from '@/components/ErrorBoundary';
import { ErrorStateBanner } from '@/components/ErrorStateBanner';
import { Input } from '@/components/ui/input';
import { Button } from '@/components/ui/button';
import { Badge } from '@/components/ui/badge';
import {
  Bookmark,
  Bot,
  Check,
  ChevronDown,
  ChevronRight,
  Compass,
  Hash,
  Layers,
  Loader2,
  Maximize2,
  MessageSquare,
  Minimize2,
  PanelLeftClose,
  PanelLeftOpen,
  Pin,
  RefreshCw,
  Search,
  Send,
  User,
  Users,
} from 'lucide-react';

interface DockedChannelPickerProps {
  selectedChat?: ChatItem;
  selectedChatId?: string | number;
  selectedTopicId?: number | null;
  onSelect: (chat: ChatItem) => void;
  onSelectTopic?: (chat: ChatItem, topicId: number | null, topicTitle?: string) => void;
  onClose?: () => void;
  onPlayVideo?: (video: CinemaVideo, forceBrowser?: boolean) => void;
  onPlayVlc?: (video: CinemaVideo) => void;
  isOpen?: boolean;
  onExited?: () => void;
}

const DOCK_WIDTH_STORAGE_KEY = 'cinema_channel_dock_width';
const MIN_DOCK_WIDTH = 240;
const MIN_ACTIVE_CHAT_DOCK_WIDTH = 460;
const MAX_DOCK_WIDTH = 640;
const EXPANDED_DOCK_WIDTH = 460;
const DOCK_ANIM_MS = 320;
const DOCK_CROSSFADE_OUT_MS = 200;
const DOCK_ANIM_EASE = 'cubic-bezier(0.22, 1, 0.36, 1)';
const DOCK_BORDER_RADIUS_PX = 12;
const DOCK_RAIL_EXPANDED_WIDTH = 184;
const DOCK_RAIL_COLLAPSED_WIDTH = 48;

interface DockMorphState {
  phase: 'prepare' | 'active';
  slotWidth: number;
  stageWidth: number;
  fromWidth: number;
  toWidth: number;
  direction: 'list-to-chat' | 'chat-to-list' | 'rail-expand' | 'rail-collapse';
  listWidth: number;
  chatWidth: number;
  railGhostExpanded: boolean | null;
}

const parseClipPathRightInset = (clipPath: string): number | null => {
  const match = clipPath.trim().match(/^inset\(\s*([^)]+)\)/i);
  if (!match) return null;
  const lengthsPart = match[1].split(/\bround\b/i)[0].trim();
  if (!lengthsPart) return null;
  const tokens = lengthsPart.split(/\s+/);
  // 1 value: all sides; 2-4 values: second token is always right inset
  const rawRight = tokens.length === 1 ? tokens[0] : tokens[1];
  if (!rawRight || !/^-?(?:\d+\.?\d*|\.\d+)(?:px)?$/i.test(rawRight)) return null;
  const val = Number.parseFloat(rawRight);
  return Number.isFinite(val) ? Math.max(0, val) : null;
};

const readStoredDockWidth = (): number | null => {
  const raw = readStorage(DOCK_WIDTH_STORAGE_KEY, '');
  if (!raw) return null;
  const parsed = Number(raw);
  if (Number.isFinite(parsed) && parsed >= MIN_DOCK_WIDTH && parsed <= MAX_DOCK_WIDTH) {
    return parsed;
  }
  return null;
};

export const DockedChannelPicker: React.FC<DockedChannelPickerProps> = ({
  selectedChat,
  selectedChatId,
  selectedTopicId,
  onSelect,
  onSelectTopic,
  onClose,
  onPlayVideo,
  onPlayVlc,
  isOpen = true,
  onExited,
}) => {
  const { addToast } = useApp();
  const { dialogs: syncedDialogs } = useSyncedDialogs();
  const [localChatsFallback, setLocalChatsFallback] = useState<ChatItem[]>([]);
  const chats = syncedDialogs.length > 0 ? syncedDialogs : localChatsFallback;
  const setChats = useCallback(
    (updater: ChatItem[] | ((prev: ChatItem[]) => ChatItem[])) => {
      if (typeof updater === 'function') {
        const next = updater(chatSyncStore.getDialogs());
        chatSyncStore.setDialogs(next);
        setLocalChatsFallback(next);
      } else {
        chatSyncStore.setDialogs(updater);
        setLocalChatsFallback(updater);
      }
    },
    []
  );
  const [loading, setLoading] = useState(false);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [search, setSearch] = useState('');
  const [filter, setFilter] = useState<'all' | 'channel' | 'user' | 'group' | 'bot' | 'saved' | 'contact'>('all');
  const [unreadOnly, setUnreadOnly] = useState(false);
  const [resolvingTarget, setResolvingTarget] = useState(false);
  const [resolveError, setResolveError] = useState<string | null>(null);
  const [activeConversation, setActiveConversation] = useState<ChatItem | null>(null);
  const [pendingJumpTarget, setPendingJumpTarget] = useState<{
    chatId: string | number;
    messageId: number;
    nonce: number;
  } | null>(null);
  const [retainedConversation, setRetainedConversation] = useState<ChatItem | null>(null);
  const [isRailExpanded, setIsRailExpanded] = useState(true);
  const [isExpanded, setIsExpanded] = useState(false);
  const [isModalMounted, setIsModalMounted] = useState(false);
  const [modalOpenVisual, setModalOpenVisual] = useState(false);
  const [customWidth, setCustomWidth] = useState<number | null>(readStoredDockWidth);
  const [isResizing, setIsResizing] = useState(false);
  const [morphState, setMorphState] = useState<DockMorphState | null>(null);
  const [settledSlotWidth, setSettledSlotWidth] = useState<number | null>(null);

  const isDesktop = useMediaQuery('(min-width: 1024px)');
  const prefersReducedMotion = useMediaQuery('(prefers-reduced-motion: reduce)');
  const isMobileOverlay = !isDesktop && Boolean(onClose);
  const isPhoneModal = isDesktop && (isExpanded || isModalMounted);
  const isClosing = isOpen === false;
  const [hasEntered, setHasEntered] = useState<boolean>(() => prefersReducedMotion);
  const [isSlideSettled, setIsSlideSettled] = useState<boolean>(() => prefersReducedMotion);
  const [isExitActive, setIsExitActive] = useState<boolean>(false);

  const asideRef = useRef<HTMLElement | null>(null);
  const clipLayerRef = useRef<HTMLDivElement | null>(null);
  const searchInputRef = useRef<HTMLInputElement | null>(null);
  const triggerElementRef = useRef<HTMLElement | null>(null);
  const dragCleanupRef = useRef<(() => void) | null>(null);
  const lastSettledWidthRef = useRef<number>(0);
  const activeConversationRef = useRef<ChatItem | null>(null);
  const isRailExpandedRef = useRef<boolean>(true);
  const customWidthRef = useRef<number | null>(customWidth);
  const morphStateRef = useRef<DockMorphState | null>(null);
  const morphGenRef = useRef(0);
  const morphRaf1Ref = useRef<number | null>(null);
  const morphRaf2Ref = useRef<number | null>(null);
  const morphTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const modalGenRef = useRef(0);
  const modalRaf1Ref = useRef<number | null>(null);
  const modalRaf2Ref = useRef<number | null>(null);
  const modalTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const openGenRef = useRef(0);
  const openRaf1Ref = useRef<number | null>(null);
  const openRaf2Ref = useRef<number | null>(null);
  const openTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const onExitedRef = useRef(onExited);

  useLayoutEffect(() => {
    activeConversationRef.current = activeConversation;
    isRailExpandedRef.current = isRailExpanded;
    customWidthRef.current = customWidth;
    morphStateRef.current = morphState;
    onExitedRef.current = onExited;
    if (!morphState && !isClosing && isDesktop && !isPhoneModal && asideRef.current) {
      const w = asideRef.current.getBoundingClientRect().width;
      if (w > 0) lastSettledWidthRef.current = Math.round(w);
    }
  });

  useEffect(() => {
    const el = asideRef.current;
    if (!el || morphState || isClosing || !isDesktop || isPhoneModal || typeof ResizeObserver === 'undefined') {
      return;
    }
    const observer = new ResizeObserver((entries) => {
      const entry = entries[0];
      const w = entry?.borderBoxSize?.[0]?.inlineSize ?? el.getBoundingClientRect().width;
      if (w > 0) {
        const rounded = Math.round(w);
        lastSettledWidthRef.current = rounded;
        setSettledSlotWidth((prev) => (prev === rounded ? prev : rounded));
      }
    });
    observer.observe(el);
    return () => observer.disconnect();
  }, [isClosing, isDesktop, isPhoneModal, morphState]);

  const cancelMorphTimers = useCallback(() => {
    if (morphRaf1Ref.current !== null) {
      cancelAnimationFrame(morphRaf1Ref.current);
      morphRaf1Ref.current = null;
    }
    if (morphRaf2Ref.current !== null) {
      cancelAnimationFrame(morphRaf2Ref.current);
      morphRaf2Ref.current = null;
    }
    if (morphTimerRef.current !== null) {
      clearTimeout(morphTimerRef.current);
      morphTimerRef.current = null;
    }
  }, []);

  const cancelMorph = useCallback(() => {
    morphGenRef.current += 1;
    cancelMorphTimers();
    morphStateRef.current = null;
    setMorphState(null);
    setRetainedConversation(null);
  }, [cancelMorphTimers]);

  const cancelModalTimers = useCallback(() => {
    if (modalRaf1Ref.current !== null) {
      cancelAnimationFrame(modalRaf1Ref.current);
      modalRaf1Ref.current = null;
    }
    if (modalRaf2Ref.current !== null) {
      cancelAnimationFrame(modalRaf2Ref.current);
      modalRaf2Ref.current = null;
    }
    if (modalTimerRef.current !== null) {
      clearTimeout(modalTimerRef.current);
      modalTimerRef.current = null;
    }
  }, []);

  const computeTargetDesktopWidth = useCallback(
    (hasActiveChat: boolean, railExpanded: boolean, cw: number | null): number => {
      const minW = hasActiveChat && railExpanded ? MIN_ACTIVE_CHAT_DOCK_WIDTH : MIN_DOCK_WIDTH;
      if (typeof window === 'undefined') {
        return cw !== null ? Math.min(Math.max(cw, minW), MAX_DOCK_WIDTH) : minW;
      }
      const parentWidth = asideRef.current?.parentElement?.getBoundingClientRect().width || window.innerWidth;
      const rightDockWidth = document.getElementById('continue-watching-dock')?.getBoundingClientRect().width || 0;
      const maxAllowed = Math.max(minW, Math.min(MAX_DOCK_WIDTH, window.innerWidth - rightDockWidth - 420));
      if (cw !== null) {
        return Math.min(Math.max(cw, minW), maxAllowed);
      }
      if (hasActiveChat && railExpanded) {
        return Math.round(Math.max(460, Math.min(560, parentWidth * 0.32)));
      }
      return Math.round(Math.max(240, Math.min(310, parentWidth * 0.21)));
    },
    []
  );

  const readLiveVisualWidth = useCallback((): number => {
    if (asideRef.current) {
      const measured = asideRef.current.getBoundingClientRect().width;
      if (measured > 0) return Math.round(measured);
    }
    const currentMorph = morphStateRef.current;
    if (currentMorph && clipLayerRef.current) {
      const computedClip = window.getComputedStyle(clipLayerRef.current).clipPath;
      const rightInset = parseClipPathRightInset(computedClip);
      if (rightInset !== null) {
        return Math.max(1, Math.min(currentMorph.stageWidth, Math.round(currentMorph.stageWidth - rightInset)));
      }
      return currentMorph.phase === 'active' ? currentMorph.toWidth : currentMorph.fromWidth;
    }
    return lastSettledWidthRef.current || computeTargetDesktopWidth(Boolean(activeConversationRef.current), isRailExpandedRef.current, customWidthRef.current);
  }, [computeTargetDesktopWidth]);

  const transitionDockView = useCallback(
    (nextActive: ChatItem | null, nextRailExpanded: boolean) => {
      const prevActive = activeConversationRef.current;
      const prevRail = isRailExpandedRef.current;
      const wasActive = Boolean(prevActive);
      const willBeActive = Boolean(nextActive);
      const canAnimate =
        isDesktop && !isPhoneModal && !isResizing && !prefersReducedMotion && !isClosing;

      if (!canAnimate) {
        cancelMorph();
        setIsRailExpanded(nextRailExpanded);
        setActiveConversation(nextActive);
        return;
      }

      const cw = customWidthRef.current;
      const fromWidth = readLiveVisualWidth();
      const toWidth = computeTargetDesktopWidth(willBeActive, nextRailExpanded, cw);

      let direction: DockMorphState['direction'] | null = null;
      let railGhostExpanded: boolean | null = null;
      if (!wasActive && willBeActive) {
        direction = 'list-to-chat';
      } else if (wasActive && !willBeActive) {
        direction = 'chat-to-list';
      } else if (wasActive && willBeActive && prevRail !== nextRailExpanded) {
        direction = nextRailExpanded ? 'rail-expand' : 'rail-collapse';
        railGhostExpanded = prevRail;
      }

      if (!direction) {
        setIsRailExpanded(nextRailExpanded);
        setActiveConversation(nextActive);
        return;
      }

      const currentMorph = morphStateRef.current;
      const slotWidth = currentMorph ? currentMorph.slotWidth : fromWidth;
      const stageWidth = Math.max(fromWidth, toWidth);
      const listWidth = direction === 'list-to-chat' ? fromWidth : toWidth;
      const chatWidth = direction === 'chat-to-list' ? fromWidth : toWidth;

      if (direction === 'chat-to-list') {
        setRetainedConversation(prevActive);
      } else {
        setRetainedConversation(null);
      }

      const gen = ++morphGenRef.current;
      cancelMorphTimers();
      setIsRailExpanded(nextRailExpanded);
      setActiveConversation(nextActive);
      setMorphState({
        phase: 'prepare',
        slotWidth,
        stageWidth,
        fromWidth,
        toWidth,
        direction,
        listWidth,
        chatWidth,
        railGhostExpanded,
      });

      morphRaf1Ref.current = requestAnimationFrame(() => {
        morphRaf1Ref.current = null;
        if (gen !== morphGenRef.current) return;
        morphRaf2Ref.current = requestAnimationFrame(() => {
          morphRaf2Ref.current = null;
          if (gen !== morphGenRef.current) return;
          setMorphState((prev) => (prev ? { ...prev, phase: 'active' } : null));
          morphTimerRef.current = setTimeout(() => {
            morphTimerRef.current = null;
            if (gen !== morphGenRef.current) return;
            morphStateRef.current = null;
            setMorphState(null);
            setRetainedConversation(null);
          }, DOCK_ANIM_MS);
        });
      });
    },
    [
      cancelMorph,
      cancelMorphTimers,
      computeTargetDesktopWidth,
      isClosing,
      isDesktop,
      isPhoneModal,
      isResizing,
      prefersReducedMotion,
      readLiveVisualWidth,
    ]
  );

  const openChatView = useCallback(
    (chat: ChatItem) => {
      // Auto-expand collapsed rail back to normal two-column width without mutating saved customWidth
      transitionDockView(chat, true);
    },
    [transitionDockView]
  );

  const closeChatView = useCallback(() => {
    setPendingJumpTarget(null);
    transitionDockView(null, isRailExpandedRef.current);
  }, [transitionDockView]);

  const setRailExpandedAnimated = useCallback(
    (expanded: boolean) => {
      const currentActive = activeConversationRef.current;
      if (!currentActive) {
        setIsRailExpanded(expanded);
        return;
      }
      transitionDockView(currentActive, expanded);
    },
    [transitionDockView]
  );

  const setPhoneModalOpen = useCallback(
    (nextOpen: boolean) => {
      if (!isDesktop) {
        cancelModalTimers();
        setIsExpanded(false);
        setIsModalMounted(false);
        setModalOpenVisual(false);
        return;
      }
      if (nextOpen) {
        cancelMorph();
        const gen = ++modalGenRef.current;
        cancelModalTimers();
        setIsExpanded(true);
        setIsModalMounted(true);
        if (prefersReducedMotion) {
          setModalOpenVisual(true);
          return;
        }
        setModalOpenVisual(false);
        modalRaf1Ref.current = requestAnimationFrame(() => {
          modalRaf1Ref.current = null;
          if (gen !== modalGenRef.current) return;
          modalRaf2Ref.current = requestAnimationFrame(() => {
            modalRaf2Ref.current = null;
            if (gen !== modalGenRef.current) return;
            setModalOpenVisual(true);
          });
        });
      } else {
        const gen = ++modalGenRef.current;
        cancelModalTimers();
        if (prefersReducedMotion) {
          setModalOpenVisual(false);
          setIsExpanded(false);
          setIsModalMounted(false);
          return;
        }
        setModalOpenVisual(false);
        modalTimerRef.current = setTimeout(() => {
          modalTimerRef.current = null;
          if (gen !== modalGenRef.current) return;
          setIsExpanded(false);
          setIsModalMounted(false);
        }, DOCK_ANIM_MS);
      }
    },
    [cancelModalTimers, cancelMorph, isDesktop, prefersReducedMotion]
  );

  useEffect(() => {
    if (isDesktop) return;
    cancelModalTimers();
    const raf = requestAnimationFrame(() => {
      setIsExpanded(false);
      setIsModalMounted(false);
      setModalOpenVisual(false);
    });
    return () => cancelAnimationFrame(raf);
  }, [cancelModalTimers, isDesktop]);

  useEffect(() => {
    const gen = ++openGenRef.current;
    if (openRaf1Ref.current !== null) {
      cancelAnimationFrame(openRaf1Ref.current);
      openRaf1Ref.current = null;
    }
    if (openRaf2Ref.current !== null) {
      cancelAnimationFrame(openRaf2Ref.current);
      openRaf2Ref.current = null;
    }
    if (openTimerRef.current !== null) {
      clearTimeout(openTimerRef.current);
      openTimerRef.current = null;
    }

    if (isOpen === false) {
      // Cancel pending morph settle timers immediately while preserving morphState.slotWidth until onExited
      morphGenRef.current += 1;
      cancelMorphTimers();
      if (prefersReducedMotion) {
        openTimerRef.current = setTimeout(() => {
          openTimerRef.current = null;
          if (gen !== openGenRef.current) return;
          onExitedRef.current?.();
        }, 0);
      } else {
        openRaf1Ref.current = requestAnimationFrame(() => {
          openRaf1Ref.current = null;
          if (gen !== openGenRef.current) return;
          openRaf2Ref.current = requestAnimationFrame(() => {
            openRaf2Ref.current = null;
            if (gen !== openGenRef.current) return;
            setIsExitActive(true);
            openTimerRef.current = setTimeout(() => {
              openTimerRef.current = null;
              if (gen !== openGenRef.current) return;
              onExitedRef.current?.();
            }, DOCK_ANIM_MS);
          });
        });
      }
    } else if (prefersReducedMotion) {
      openRaf1Ref.current = requestAnimationFrame(() => {
        openRaf1Ref.current = null;
        if (gen !== openGenRef.current) return;
        if (morphStateRef.current && morphTimerRef.current === null) {
          morphStateRef.current = null;
          setMorphState(null);
          setRetainedConversation(null);
        }
        setHasEntered(true);
        setIsSlideSettled(true);
        setIsExitActive(false);
      });
    } else {
      openRaf1Ref.current = requestAnimationFrame(() => {
        openRaf1Ref.current = null;
        if (gen !== openGenRef.current) return;
        if (morphStateRef.current && morphTimerRef.current === null) {
          morphStateRef.current = null;
          setMorphState(null);
          setRetainedConversation(null);
        }
        openRaf2Ref.current = requestAnimationFrame(() => {
          openRaf2Ref.current = null;
          if (gen !== openGenRef.current) return;
          setHasEntered(true);
          openTimerRef.current = setTimeout(() => {
            openTimerRef.current = null;
            if (gen !== openGenRef.current) return;
            setIsSlideSettled(true);
            setIsExitActive(false);
          }, DOCK_ANIM_MS);
        });
      });
    }

    return () => {
      if (openRaf1Ref.current !== null) {
        cancelAnimationFrame(openRaf1Ref.current);
        openRaf1Ref.current = null;
      }
      if (openRaf2Ref.current !== null) {
        cancelAnimationFrame(openRaf2Ref.current);
        openRaf2Ref.current = null;
      }
      if (openTimerRef.current !== null) {
        clearTimeout(openTimerRef.current);
        openTimerRef.current = null;
      }
    };
  }, [cancelMorphTimers, isOpen, prefersReducedMotion]);

  useEffect(() => {
    return () => {
      cancelMorphTimers();
      cancelModalTimers();
      if (openRaf1Ref.current !== null) cancelAnimationFrame(openRaf1Ref.current);
      if (openRaf2Ref.current !== null) cancelAnimationFrame(openRaf2Ref.current);
      if (openTimerRef.current !== null) clearTimeout(openTimerRef.current);
    };
  }, [cancelModalTimers, cancelMorphTimers]);
  const [expandedForumIds, setExpandedForumIds] = useState<Set<string>>(() => new Set());
  const [topicsByChatId, setTopicsByChatId] = useState<Record<string, ForumTopicItem[]>>({});
  const [topicsLoadingByChatId, setTopicsLoadingByChatId] = useState<Record<string, boolean>>({});
  const [topicsErrorByChatId, setTopicsErrorByChatId] = useState<Record<string, string | null>>({});
  const [activeTopic, setActiveTopic] = useState<{
    chatId: string;
    topicId: number | null;
    title?: string;
  } | null>(null);

  useEffect(() => {
    const handleLocateInChat = async (e: Event) => {
      const detail = (e as CustomEvent<{ chatId: string | number; messageId: number; chatTitle?: string }>).detail;
      if (!detail?.chatId || !detail?.messageId) return;
      const targetIdStr = String(detail.chatId);
      let targetChat = chats.find(
        (c) => String(c.id) === targetIdStr || (c.canonical_peer_id && String(c.canonical_peer_id) === targetIdStr)
      );
      if (!targetChat) {
        try {
          const res = await api.resolveChat(targetIdStr, false);
          if (res?.chat) {
            targetChat = res.chat;
            setChats((prev) =>
              prev.some((c) => String(c.id) === String(res.chat.id)) ? prev : [res.chat, ...prev]
            );
          }
        } catch {
          targetChat = {
            id: detail.chatId,
            name: detail.chatTitle || targetIdStr,
            title: detail.chatTitle || targetIdStr,
            type: 'channel',
            unread_count: 0,
          } as ChatItem;
        }
      }
      if (targetChat) {
        setPendingJumpTarget({
          chatId: targetChat.id,
          messageId: detail.messageId,
          nonce: Date.now(),
        });
        setActiveTopic(null);
        openChatView(targetChat);
        onSelect(targetChat);
      }
    };
    window.addEventListener('tg:locate-in-chat', handleLocateInChat);
    return () => window.removeEventListener('tg:locate-in-chat', handleLocateInChat);
  }, [chats, onSelect, openChatView, setChats]);

  useEffect(() => {
    return () => {
      dragCleanupRef.current?.();
      dragCleanupRef.current = null;
    };
  }, []);

  useEffect(() => {
    if (!isMobileOverlay) return;

    triggerElementRef.current = (document.activeElement && document.activeElement !== document.body)
      ? (document.activeElement as HTMLElement)
      : document.querySelector<HTMLElement>('button[aria-label="Open Channels & Chats Sidebar"]');

    const timer = setTimeout(() => {
      if (searchInputRef.current) {
        searchInputRef.current.focus();
      } else if (asideRef.current) {
        const firstFocusable = asideRef.current.querySelector<HTMLElement>(
          'button:not([disabled]), [href], input:not([disabled]), select:not([disabled]), [tabindex]:not([tabindex="-1"])'
        );
        firstFocusable?.focus();
      }
    }, 50);

    const handleKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        e.preventDefault();
        onClose?.();
        return;
      }

      if (e.key === 'Tab' && asideRef.current) {
        const focusable = Array.from(asideRef.current.querySelectorAll<HTMLElement>(
          'button:not([disabled]), [href], input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])'
        )).filter((el) => el.offsetParent !== null || el.getClientRects().length > 0);
        if (focusable.length === 0) return;
        const first = focusable[0];
        const last = focusable[focusable.length - 1];

        if (!asideRef.current.contains(document.activeElement)) {
          e.preventDefault();
          first.focus();
          return;
        }

        if (e.shiftKey) {
          if (document.activeElement === first) {
            e.preventDefault();
            last.focus();
          }
        } else {
          if (document.activeElement === last) {
            e.preventDefault();
            first.focus();
          }
        }
      }
    };

    window.addEventListener('keydown', handleKeyDown);
    let restoreTimer: ReturnType<typeof setTimeout> | null = null;
    return () => {
      clearTimeout(timer);
      if (restoreTimer) clearTimeout(restoreTimer);
      window.removeEventListener('keydown', handleKeyDown);
      restoreTimer = setTimeout(() => {
        const btn = (triggerElementRef.current && triggerElementRef.current.isConnected)
          ? triggerElementRef.current
          : document.querySelector<HTMLElement>('button[aria-label="Open Channels & Chats Sidebar"]');
        btn?.focus();
      }, 80);
    };
  }, [isMobileOverlay, onClose]);

  const topicsByChatIdRef = useRef<Record<string, ForumTopicItem[]>>({});
  const topicsInFlightRef = useRef<Set<string>>(new Set());
  useEffect(() => {
    topicsByChatIdRef.current = topicsByChatId;
  }, [topicsByChatId]);

  const fetchForumTopics = useCallback(async (chatId: string | number, force = false) => {
    const key = String(chatId);
    if (topicsInFlightRef.current.has(key)) {
      return;
    }
    if (!force && Object.prototype.hasOwnProperty.call(topicsByChatIdRef.current, key)) {
      return;
    }
    topicsInFlightRef.current.add(key);
    setTopicsLoadingByChatId((prev) => ({ ...prev, [key]: true }));
    setTopicsErrorByChatId((prev) => ({ ...prev, [key]: null }));
    try {
      const list = await api.getChatTopics(chatId);
      setTopicsByChatId((prev) => ({ ...prev, [key]: Array.isArray(list) ? list : [] }));
    } catch (err: any) {
      setTopicsErrorByChatId((prev) => ({
        ...prev,
        [key]: err?.message || 'Failed to load topics.',
      }));
    } finally {
      topicsInFlightRef.current.delete(key);
      setTopicsLoadingByChatId((prev) => ({ ...prev, [key]: false }));
    }
  }, []);

  const toggleForumExpanded = useCallback((chat: ChatItem) => {
    const key = String(chat.id);
    const isCurrentlyExpanded = expandedForumIds.has(key);
    setExpandedForumIds((prev) => {
      const next = new Set(prev);
      if (isCurrentlyExpanded) {
        next.delete(key);
      } else {
        next.add(key);
      }
      return next;
    });
    if (!isCurrentlyExpanded) {
      void fetchForumTopics(chat.id, false);
    }
  }, [expandedForumIds, fetchForumTopics]);

  const loadChats = useCallback(async (forceRefresh = false) => {
    setLoading(true);
    setLoadError(null);
    const fetchStartedAt = Date.now();
    try {
      const data = await api.getChats(forceRefresh);
      chatSyncStore.setDialogs(data, fetchStartedAt);
      const nextDialogs = chatSyncStore.getDialogs();
      setLocalChatsFallback(nextDialogs);
      setActiveConversation((cur) => {
        if (!cur) return cur;
        const fresh = nextDialogs.find((c) => String(c.id) === String(cur.id));
        return fresh ? { ...cur, ...fresh } : cur;
      });
      if (forceRefresh) {
        const expandedKeys = Array.from(expandedForumIds);
        setTopicsByChatId((prev) => {
          const retained: Record<string, ForumTopicItem[]> = {};
          for (const k of expandedKeys) {
            if (prev[k]) retained[k] = prev[k];
          }
          return retained;
        });
        for (const k of expandedKeys) {
          void fetchForumTopics(k, true);
        }
      }
    } catch (e: any) {
      setLoadError(e?.message || 'Failed to load chats.');
    } finally {
      setLoading(false);
    }
  }, [expandedForumIds, fetchForumTopics]);

  useEffect(() => {
    let active = true;
    chatSyncStore.ensureStarted();
    void (async () => {
      if (!active) return;
      setLoading(true);
      setLoadError(null);
      const fetchStartedAt = Date.now();
      try {
        const data = await api.getChats(false);
        if (active) {
          chatSyncStore.setDialogs(data, fetchStartedAt);
          setLocalChatsFallback(chatSyncStore.getDialogs());
        }
      } catch (e: any) {
        if (active) setLoadError(e?.message || 'Failed to load chats.');
      } finally {
        if (active) setLoading(false);
      }
    })();

    return () => {
      active = false;
    };
  }, []);

  const persistWidth = useCallback((width: number | null) => {
    setCustomWidth(width);
    if (width === null) {
      writeStorage(DOCK_WIDTH_STORAGE_KEY, '');
    } else {
      writeStorage(DOCK_WIDTH_STORAGE_KEY, String(width));
    }
  }, []);

  const effectiveMinDockWidth =
    activeConversation && isRailExpanded ? MIN_ACTIVE_CHAT_DOCK_WIDTH : MIN_DOCK_WIDTH;

  const getMaxAllowedWidth = () => {
    if (typeof window === 'undefined') return MAX_DOCK_WIDTH;
    const rightDockWidth = document.getElementById('continue-watching-dock')?.getBoundingClientRect().width || 0;
    return Math.max(
      effectiveMinDockWidth,
      Math.min(MAX_DOCK_WIDTH, window.innerWidth - rightDockWidth - 420)
    );
  };

  const handleResizePointerDown = (e: React.PointerEvent<HTMLDivElement>) => {
    if (!isDesktop || !asideRef.current) return;
    e.preventDefault();
    cancelMorph();
    dragCleanupRef.current?.();
    const startX = e.clientX;
    const startWidth = asideRef.current.getBoundingClientRect().width;
    setIsResizing(true);

    const maxAllowedForViewport = getMaxAllowedWidth();

    const handlePointerMove = (moveEvent: PointerEvent) => {
      const delta = moveEvent.clientX - startX;
      const nextWidth = Math.round(
        Math.max(effectiveMinDockWidth, Math.min(maxAllowedForViewport, startWidth + delta))
      );
      setCustomWidth(nextWidth);
    };

    const cleanupDrag = () => {
      window.removeEventListener('pointermove', handlePointerMove);
      window.removeEventListener('pointerup', handlePointerUp);
      window.removeEventListener('pointercancel', handlePointerUp);
      dragCleanupRef.current = null;
    };

    const handlePointerUp = (upEvent: PointerEvent) => {
      cleanupDrag();
      setIsResizing(false);

      const delta = upEvent.clientX - startX;
      const finalWidth = Math.round(
        Math.max(effectiveMinDockWidth, Math.min(maxAllowedForViewport, startWidth + delta))
      );
      persistWidth(finalWidth);
    };

    dragCleanupRef.current = cleanupDrag;
    window.addEventListener('pointermove', handlePointerMove);
    window.addEventListener('pointerup', handlePointerUp);
    window.addEventListener('pointercancel', handlePointerUp);
  };

  const handleResizeKeyDown = (e: React.KeyboardEvent<HTMLDivElement>) => {
    if (!isDesktop || !asideRef.current) return;
    const current = customWidth ?? Math.round(asideRef.current.getBoundingClientRect().width);
    const maxAllowed = getMaxAllowedWidth();
    if (e.key === 'ArrowRight') {
      e.preventDefault();
      persistWidth(Math.min(maxAllowed, current + 20));
    } else if (e.key === 'ArrowLeft') {
      e.preventDefault();
      persistWidth(Math.max(effectiveMinDockWidth, current - 20));
    } else if (e.key === 'Home') {
      e.preventDefault();
      persistWidth(null);
      setPhoneModalOpen(false);
    }
  };

  const filteredChats = chats.filter((c) => {
    const matchesSearch =
      c.name.toLowerCase().includes(search.toLowerCase()) ||
      (c.username && c.username.toLowerCase().includes(search.toLowerCase()));

    if (!matchesSearch) return false;
    if (unreadOnly && !(c.unread_count && c.unread_count > 0)) return false;

    if (filter === 'all') {
      if (search.trim()) return true;
      return c.type !== 'contact' && !c.is_contact;
    }
    if (filter === 'saved') return c.type === 'saved_messages';
    if (filter === 'channel') return c.type === 'channel' || c.type === 'supergroup';
    if (filter === 'user') return c.type === 'user';
    if (filter === 'group') return c.type === 'group' || c.type === 'supergroup';
    if (filter === 'bot') return c.type === 'bot';
    if (filter === 'contact') return c.type === 'contact' || Boolean(c.is_contact);

    return true;
  });

  const looksLikeTelegramHandle =
    /^(?:@|(?:https?:\/\/)?(?:www\.)?(?:t\.me|telegram\.me|telegram\.dog)\/|tg:\/\/)/i.test(search.trim());

  const handleOpenChat = (chat: ChatItem) => {
    setPendingJumpTarget(null);
    if (chat.is_forum) {
      closeChatView();
      const key = String(chat.id);
      setExpandedForumIds((prev) => {
        if (prev.has(key)) return prev;
        const next = new Set(prev);
        next.add(key);
        return next;
      });
      void fetchForumTopics(chat.id, false);
      return;
    }
    setActiveTopic(null);
    openChatView(chat);
    onSelect(chat);
  };

  const handleOpenTopic = (chat: ChatItem, topicId: number | null, topicTitle?: string) => {
    setPendingJumpTarget(null);
    setActiveTopic({ chatId: String(chat.id), topicId, title: topicTitle });
    if (onSelectTopic) {
      onSelectTopic(chat, topicId, topicTitle);
      if (isMobileOverlay) {
        onClose?.();
      }
    } else {
      onSelect(chat);
      setActiveConversation(chat);
    }
  };

  const handleResolveAndOpen = useCallback(
    async (query: string, join = false, targetMeta?: TelegramTargetInfo): Promise<boolean> => {
      const clean = query.trim();
      if (!clean) return false;
      setResolvingTarget(true);
      setResolveError(null);
      try {
        const res = await api.resolveChat(clean, join);
        if (res?.chat) {
          setChats((prev) => {
            if (prev.some((c) => String(c.id) === String(res.chat.id))) return prev;
            return [res.chat, ...prev];
          });
          const targetMsgId = res.message_id ?? targetMeta?.messageId;
          if (targetMsgId && targetMsgId > 0) {
            setPendingJumpTarget({
              chatId: res.chat.id,
              messageId: targetMsgId,
              nonce: Date.now(),
            });
          } else {
            setPendingJumpTarget(null);
          }
          setActiveTopic(null);
          openChatView(res.chat);
          onSelect(res.chat);
          return true;
        }
        return false;
      } catch (err: any) {
        const errMsg = err?.message || `Could not open ${clean}`;
        setResolveError(errMsg);
        addToast({ type: 'error', title: 'Could Not Open Link', message: errMsg });
        return false;
      } finally {
        setResolvingTarget(false);
      }
    },
    [addToast, onSelect, openChatView, setChats]
  );

  const handleChatRead = useCallback((chatId: string | number) => {
    chatSyncStore.markDialogUnreadZero(chatId);
    setActiveConversation((cur) =>
      cur && String(cur.id) === String(chatId) && cur.unread_count
        ? { ...cur, unread_count: 0 }
        : cur
    );
  }, []);

  const getChatIcon = (type: ChatItem['type']) => {
    switch (type) {
      case 'saved_messages':
        return <Bookmark className="w-3.5 h-3.5 text-sky-600 dark:text-sky-400" />;
      case 'channel':
        return <Hash className="w-3.5 h-3.5 text-emerald-600 dark:text-emerald-400" />;
      case 'supergroup':
      case 'group':
        return <Users className="w-3.5 h-3.5 text-violet-600 dark:text-violet-400" />;
      case 'bot':
        return <Bot className="w-3.5 h-3.5 text-cyan-600 dark:text-cyan-400" />;
      case 'user':
        return <MessageSquare className="w-3.5 h-3.5 text-amber-600 dark:text-amber-400" />;
      case 'contact':
        return <User className="w-3.5 h-3.5 text-blue-600 dark:text-blue-400" />;
      default:
        return <MessageSquare className="w-3.5 h-3.5 text-muted-foreground" />;
    }
  };

  const isMorphing = Boolean(morphState && isDesktop && !isPhoneModal && !isResizing && !isClosing);
  const shownConversation = activeConversation ?? (isMorphing ? retainedConversation : null);
  const isChatVisibleInTree = Boolean(shownConversation);
  const isListVisibleInTree = !activeConversation || (isMorphing && morphState?.direction === 'list-to-chat');

  const desktopWidthClasses = isPhoneModal
    ? 'fixed inset-0 z-50 flex items-center justify-center p-3 sm:p-5'
    : activeConversation && isRailExpanded
    ? 'static z-auto w-[32%] min-w-[460px] max-w-[560px] p-0 bg-transparent shadow-none'
    : 'static z-auto w-[21%] min-w-[240px] max-w-[310px] p-0 bg-transparent shadow-none';

  const resolvedDesktopWidth =
    customWidth !== null
      ? Math.min(Math.max(customWidth, effectiveMinDockWidth), getMaxAllowedWidth())
      : null;

  const isFullySettled = hasEntered && !isClosing && isSlideSettled && !isExitActive;
  const isPreparingExitFromSettled = isClosing && isSlideSettled && !isExitActive;
  const slideVisible = hasEntered && (!isClosing || isPreparingExitFromSettled);
  const shouldSlideTransition =
    !isResizing && !isPhoneModal && !prefersReducedMotion && hasEntered && !isPreparingExitFromSettled;
  const mobileBackdropVisible = slideVisible;

  const liveSlotTransition =
    !isResizing && !isPhoneModal && !prefersReducedMotion
      ? `width ${DOCK_ANIM_MS}ms ${DOCK_ANIM_EASE}, min-width ${DOCK_ANIM_MS}ms ${DOCK_ANIM_EASE}, max-width ${DOCK_ANIM_MS}ms ${DOCK_ANIM_EASE}`
      : 'none';

  const openCloseTargetWidth =
    resolvedDesktopWidth ??
    settledSlotWidth ??
    (activeConversation && isRailExpanded ? 460 : 280);

  const desktopInlineStyle: React.CSSProperties | undefined =
    isDesktop && !isPhoneModal
      ? isMorphing && morphState
        ? {
            width: `${morphState.phase === 'active' ? morphState.toWidth : morphState.fromWidth}px`,
            minWidth: `${morphState.phase === 'active' ? morphState.toWidth : morphState.fromWidth}px`,
            maxWidth: `${morphState.phase === 'active' ? morphState.toWidth : morphState.fromWidth}px`,
            overflow: 'hidden',
            transition: morphState.phase === 'active' ? liveSlotTransition : 'none',
            willChange: 'width',
          }
        : !isFullySettled
        ? {
            width: `${slideVisible ? (morphState?.slotWidth || openCloseTargetWidth) : 0}px`,
            minWidth: `${slideVisible ? (morphState?.slotWidth || openCloseTargetWidth) : 0}px`,
            maxWidth: `${slideVisible ? (morphState?.slotWidth || openCloseTargetWidth) : 0}px`,
            overflow: 'hidden',
            transition: shouldSlideTransition ? liveSlotTransition : 'none',
            willChange: 'width',
          }
        : resolvedDesktopWidth !== null
        ? {
            width: `${resolvedDesktopWidth}px`,
            minWidth: `${effectiveMinDockWidth}px`,
            maxWidth: `${MAX_DOCK_WIDTH}px`,
          }
        : undefined
      : undefined;

  const currentEdgeWidth = morphState
    ? morphState.phase === 'active'
      ? morphState.toWidth
      : morphState.fromWidth
    : 0;

  const renderRailContent = (expanded: boolean, isGhost = false) => {
    if (!shownConversation) return null;
    const railWidthClass = expanded ? 'w-[184px] gap-1' : 'w-12 items-center gap-2';
    return (
      <div
        aria-label={isGhost ? undefined : 'Quick switch chats'}
        aria-hidden={isGhost ? 'true' : undefined}
        inert={isGhost ? true : undefined}
        className={`${railWidthClass} h-full shrink-0 flex flex-col py-1.5 px-1.5 border-r border-border/50 overflow-y-auto overflow-x-hidden scrollbar-thin ${
          isGhost ? 'pointer-events-none' : ''
        }`}
      >
        {expanded ? (
          <div className="flex items-center gap-1 shrink-0">
            <button
              type="button"
              tabIndex={isGhost ? -1 : undefined}
              onClick={closeChatView}
              title="All Telegram Chats"
              aria-label="All Telegram Chats"
              className="flex-1 min-w-0 h-8 px-2 rounded-lg flex items-center gap-1.5 text-[11px] font-medium text-muted-foreground hover:text-foreground hover:bg-muted/70 transition-colors cursor-pointer border border-border/60 bg-background/40"
            >
              <PanelLeftOpen className="w-3.5 h-3.5 shrink-0" />
              <span className="truncate">All chats</span>
            </button>
            <button
              type="button"
              tabIndex={isGhost ? -1 : undefined}
              onClick={() => setRailExpandedAnimated(false)}
              title="Collapse chat list"
              aria-label="Collapse chat list"
              className="w-7 h-8 rounded-lg flex items-center justify-center text-muted-foreground hover:text-foreground hover:bg-muted/70 transition-colors cursor-pointer shrink-0 border border-border/60 bg-background/40"
            >
              <PanelLeftClose className="w-3.5 h-3.5" />
            </button>
          </div>
        ) : (
          <>
            <button
              type="button"
              tabIndex={isGhost ? -1 : undefined}
              onClick={() => setRailExpandedAnimated(true)}
              title="Expand chat list"
              aria-label="Expand chat list"
              className="w-8 h-8 rounded-xl flex items-center justify-center text-muted-foreground hover:text-foreground hover:bg-muted/70 transition-colors cursor-pointer shrink-0 border border-border/60 bg-background/40"
            >
              <ChevronRight className="w-4 h-4" />
            </button>
            <button
              type="button"
              tabIndex={isGhost ? -1 : undefined}
              onClick={closeChatView}
              title="All Telegram Chats"
              aria-label="All Telegram Chats"
              className="w-8 h-8 rounded-xl flex items-center justify-center text-muted-foreground hover:text-foreground hover:bg-muted/70 transition-colors cursor-pointer shrink-0 border border-border/60 bg-background/40"
            >
              <PanelLeftOpen className="w-4 h-4" />
            </button>
          </>
        )}
        <div className={`${expanded ? 'w-full' : 'w-6'} h-px bg-border/50 shrink-0`} />
        {(filteredChats.some((c) => String(c.id) === String(shownConversation.id))
          ? filteredChats
          : [shownConversation, ...filteredChats]
        ).map((railChat) => {
          const isRailActive = String(railChat.id) === String(shownConversation.id);
          const unreadCount = Number(railChat.unread_count || 0);
          const unreadLabel = unreadCount > 99 ? '99+' : String(unreadCount);

          if (expanded) {
            return (
              <button
                key={railChat.id}
                type="button"
                tabIndex={isGhost ? -1 : undefined}
                onClick={() => handleOpenChat(railChat)}
                title={railChat.name}
                aria-label={railChat.name}
                aria-current={isRailActive ? 'true' : undefined}
                className={`w-full flex items-center gap-2 px-1.5 py-1.5 rounded-lg text-left transition-colors duration-150 cursor-pointer shrink-0 ${
                  isRailActive
                    ? 'bg-primary/15 text-foreground ring-1 ring-primary/40 shadow-2xs'
                    : 'text-foreground/85 hover:bg-muted/70 hover:text-foreground'
                }`}
              >
                <div
                  className={`relative w-7 h-7 rounded-full overflow-hidden flex items-center justify-center shrink-0 bg-accent/60 ${
                    isRailActive ? 'ring-2 ring-primary/70' : ''
                  }`}
                >
                  {getChatIcon(railChat.type)}
                  {railChat.photo_url && (
                    <img
                      key={railChat.photo_url}
                      src={railChat.photo_url}
                      alt=""
                      className="absolute inset-0 w-full h-full object-cover"
                      onError={(e) => {
                        (e.currentTarget as HTMLElement).style.display = 'none';
                      }}
                    />
                  )}
                </div>
                <span
                  className={`flex-1 min-w-0 truncate text-[11px] leading-tight ${
                    isRailActive ? 'font-semibold text-foreground' : 'font-medium'
                  }`}
                >
                  {railChat.name}
                </span>
                {unreadCount > 0 && !isRailActive && (
                  <span
                    aria-hidden="true"
                    className="min-w-[18px] h-[18px] px-1 rounded-full bg-sky-500 text-white text-[10px] font-bold leading-none flex items-center justify-center shrink-0 shadow-2xs"
                  >
                    {unreadLabel}
                  </span>
                )}
              </button>
            );
          }

          return (
            <button
              key={railChat.id}
              type="button"
              tabIndex={isGhost ? -1 : undefined}
              onClick={() => handleOpenChat(railChat)}
              title={railChat.name}
              aria-label={railChat.name}
              aria-current={isRailActive ? 'true' : undefined}
              className={`relative w-8 h-8 flex items-center justify-center transition-colors duration-150 cursor-pointer shrink-0 ${
                isRailActive
                  ? 'rounded-xl ring-2 ring-primary ring-offset-2 ring-offset-card bg-primary/15 shadow-sm'
                  : 'rounded-full hover:rounded-xl opacity-85 hover:opacity-100 bg-accent/60'
              }`}
            >
              <div
                className={`relative w-full h-full overflow-hidden flex items-center justify-center transition-[border-radius] duration-150 ${
                  isRailActive ? 'rounded-xl' : 'rounded-full hover:rounded-xl'
                }`}
              >
                {getChatIcon(railChat.type)}
                {railChat.photo_url && (
                  <img
                    key={railChat.photo_url}
                    src={railChat.photo_url}
                    alt=""
                    className="absolute inset-0 w-full h-full object-cover"
                    onError={(e) => {
                      (e.currentTarget as HTMLElement).style.display = 'none';
                    }}
                  />
                )}
              </div>
              {unreadCount > 0 && !isRailActive && (
                <span
                  aria-hidden="true"
                  className="absolute -top-1 -right-1 min-w-[16px] h-4 px-1 rounded-full bg-sky-500 text-white text-[9px] font-bold leading-none flex items-center justify-center ring-2 ring-card shadow-xs"
                >
                  {unreadLabel}
                </span>
              )}
            </button>
          );
        })}
      </div>
    );
  };

  const renderChannelListContent = (isGhost = false) => (
    <>
      <div className="flex items-center justify-between pb-1.5 border-b border-border/50 shrink-0 px-0.5">
        <div className="flex items-center gap-1.5 min-w-0">
          <Send className="w-3.5 h-3.5 text-sky-600 dark:text-sky-400 shrink-0" />
          <h3 className="text-xs font-semibold text-foreground truncate">Telegram Chats</h3>
          <Badge variant="outline" className="text-[10px] h-4 px-1.5 border-primary/30 text-primary bg-primary/10 font-mono shrink-0">
            {filteredChats.length}
          </Badge>
        </div>
        <div className="flex items-center gap-0.5 shrink-0">
          <button
            type="button"
            tabIndex={isGhost ? -1 : undefined}
            onClick={() => setUnreadOnly((v) => !v)}
            aria-pressed={unreadOnly}
            title={unreadOnly ? 'Showing unread chats only' : 'Filter unread chats'}
            className={`h-7 px-1.5 rounded-md text-[10px] font-semibold transition-colors cursor-pointer ${
              unreadOnly
                ? 'bg-primary/15 text-primary border border-primary/30'
                : 'text-muted-foreground hover:text-foreground hover:bg-muted/60'
            }`}
          >
            Unread
          </button>
          <Button
            variant="ghost"
            size="sm"
            tabIndex={isGhost ? -1 : undefined}
            onClick={() => loadChats(true)}
            disabled={loading}
            aria-label="Refresh dialogs"
            className="h-7 w-7 p-0 text-muted-foreground hover:text-foreground cursor-pointer"
            title="Refresh dialogs"
          >
            <RefreshCw className={`w-3.5 h-3.5 ${loading ? 'animate-spin' : ''}`} />
          </Button>
          {isDesktop && (
            <Button
              variant="ghost"
              size="sm"
              tabIndex={isGhost ? -1 : undefined}
              onClick={() => setPhoneModalOpen(!modalOpenVisual)}
              aria-label={modalOpenVisual ? 'Compact dock width' : 'Open phone-ratio Telegram'}
              className="h-7 w-7 p-0 text-muted-foreground hover:text-foreground cursor-pointer"
              title={modalOpenVisual ? 'Compact dock width' : 'Open phone-ratio Telegram'}
            >
              {modalOpenVisual ? <Minimize2 className="w-3.5 h-3.5" /> : <Maximize2 className="w-3.5 h-3.5" />}
            </Button>
          )}
          {isMobileOverlay && onClose && (
            <button
              type="button"
              tabIndex={isGhost ? -1 : undefined}
              onClick={onClose}
              className="p-1.5 min-w-[36px] min-h-[36px] sm:min-w-[28px] sm:min-h-[28px] flex items-center justify-center rounded-md text-muted-foreground hover:text-foreground hover:bg-muted/60 transition-colors cursor-pointer"
              title="Close Telegram Chat Dock (Ctrl+B)"
              aria-label="Close channels sidebar"
            >
              <PanelLeftClose className="w-4 h-4" />
            </button>
          )}
        </div>
      </div>

      <div className="relative shrink-0">
        <Search className="w-3 h-3 absolute left-2 top-1/2 -translate-y-1/2 text-muted-foreground" />
        <Input
          ref={isGhost ? undefined : searchInputRef}
          tabIndex={isGhost ? -1 : undefined}
          aria-label="Search chats and channels"
          placeholder="Search chats, @user, or t.me link..."
          value={search}
          onChange={(e) => {
            setSearch(e.target.value);
            if (resolveError) setResolveError(null);
          }}
          onKeyDown={(e) => {
            if (e.key === 'Enter' && looksLikeTelegramHandle) {
              e.preventDefault();
              void handleResolveAndOpen(search, false);
            }
          }}
          className="pl-7 h-7 text-xs bg-background/60"
        />
      </div>

      {looksLikeTelegramHandle && (
        <button
          type="button"
          tabIndex={isGhost ? -1 : undefined}
          disabled={resolvingTarget}
          onClick={() => void handleResolveAndOpen(search, false)}
          className="w-full px-2 py-1.5 rounded-lg bg-sky-500/10 hover:bg-sky-500/20 border border-sky-500/30 text-[11px] font-medium text-sky-600 dark:text-sky-400 flex items-center justify-between gap-2 cursor-pointer shrink-0"
        >
          <span className="flex items-center gap-1.5 truncate">
            {resolvingTarget ? (
              <Loader2 className="w-3 h-3 animate-spin shrink-0" />
            ) : (
              <Compass className="w-3 h-3 shrink-0" />
            )}
            <span className="truncate">Open {search.trim()} in Telegram</span>
          </span>
          <ChevronRight className="w-3 h-3 shrink-0" />
        </button>
      )}

      {resolveError && (
        <p className="text-[10px] text-destructive px-1 shrink-0">{resolveError}</p>
      )}

      <div className="flex items-center gap-1 flex-wrap pb-0.5 shrink-0">
        {(
          [
            { id: 'all', label: 'All' },
            { id: 'channel', label: 'Channels' },
            { id: 'user', label: 'Chats' },
            { id: 'group', label: 'Groups' },
            { id: 'bot', label: 'Bots' },
            { id: 'saved', label: 'Saved' },
            { id: 'contact', label: 'Contacts' },
          ] as const
        ).map((tab) => (
          <button
            type="button"
            tabIndex={isGhost ? -1 : undefined}
            key={tab.id}
            onClick={() => setFilter(tab.id)}
            className={`text-[11px] px-2 py-0.5 min-h-[28px] rounded-full whitespace-nowrap transition-colors cursor-pointer flex items-center justify-center shrink-0 ${
              filter === tab.id
                ? 'bg-primary text-primary-foreground font-semibold shadow-xs'
                : 'bg-muted/50 text-muted-foreground hover:text-foreground hover:bg-muted font-medium'
            }`}
          >
            {tab.label}
          </button>
        ))}
      </div>

      <div className="flex-1 min-h-0 overflow-y-auto overflow-x-hidden space-y-1 pr-1 scrollbar-thin cinema-scroll-smooth">
        {loadError && chats.length === 0 ? (
          <div className="p-2">
            <ErrorStateBanner
              compact
              error={{
                title: 'Dialogs Unavailable',
                message: loadError,
                context: 'Telegram Chat Dock',
                endpoint: 'GET /api/chats',
              }}
              onRetry={() => void loadChats(true)}
            />
          </div>
        ) : loading && chats.length === 0 ? (
          <div className="p-8 text-center text-xs text-muted-foreground space-y-2.5">
            <RefreshCw className="w-4 h-4 mx-auto animate-spin text-primary" />
            <div className="w-32 h-1 mx-auto rounded-full bg-muted overflow-hidden">
              <div className="h-full bg-primary rounded-full tg-progress-indeterminate" />
            </div>
            <div>Loading channels...</div>
          </div>
        ) : filteredChats.length === 0 ? (
          <div className="p-6 text-center text-xs text-muted-foreground">
            No matching channels found.
          </div>
        ) : (
          filteredChats.map((chat) => {
            const currentId = selectedChat?.id ?? selectedChatId;
            const isSelected =
              String(chat.id) === String(currentId) ||
              ((currentId === 'me' || currentId === 'self') && chat.type === 'saved_messages') ||
              String(chat.id).replace(/^-100/, '').replace(/^-/, '') === String(currentId).replace(/^-100/, '').replace(/^-/, '');
            const isUnread = Boolean(chat.unread_count && chat.unread_count > 0);
            const isForum = Boolean(chat.is_forum);
            const chatKey = String(chat.id);
            const isForumExpanded = isForum && expandedForumIds.has(chatKey);
            const forumTopics = isForum ? topicsByChatId[chatKey] || [] : [];
            const isTopicsLoading = isForum && Boolean(topicsLoadingByChatId[chatKey]);
            const topicsError = isForum ? topicsErrorByChatId[chatKey] : null;
            const currentTopicForChat: number | null | undefined =
              isSelected && selectedTopicId !== undefined
                ? selectedTopicId
                : activeTopic?.chatId === chatKey
                  ? activeTopic.topicId
                  : undefined;

            const rowInner = (
              <>
                <div className="flex items-center gap-2 min-w-0">
                  <div className="relative w-7 h-7 rounded-full bg-accent flex items-center justify-center shrink-0 overflow-hidden">
                    {getChatIcon(chat.type)}
                    {chat.photo_url && (
                      <img
                        key={chat.photo_url}
                        src={chat.photo_url}
                        alt=""
                        className="absolute inset-0 w-full h-full object-cover"
                        onError={(e) => {
                          (e.currentTarget as HTMLElement).style.display = 'none';
                        }}
                      />
                    )}
                  </div>
                  <div className="min-w-0">
                    <div className="text-xs font-medium truncate flex items-center gap-1.5">
                      {isUnread && <span className="w-2 h-2 rounded-full bg-sky-400 shrink-0" aria-hidden="true" />}
                      <span className={`truncate ${isSelected ? 'text-primary font-semibold' : isUnread ? 'font-semibold text-foreground' : 'text-foreground'}`}>
                        {chat.name}
                      </span>
                      {chat.pinned && <Pin className="w-2.5 h-2.5 text-muted-foreground rotate-45 shrink-0" />}
                      {chat.type === 'bot' && (
                        <Badge variant="outline" className="text-[10px] px-1 py-0 h-3.5 border-cyan-500/40 text-cyan-700 dark:text-cyan-400 bg-cyan-500/15 font-semibold tracking-wide">
                          BOT
                        </Badge>
                      )}
                    </div>
                    <div className="text-[11px] text-muted-foreground truncate">
                      {chat.username
                        ? `@${chat.username}`
                        : isForum
                          ? 'Forum Group'
                          : chat.type === 'user'
                            ? 'Direct Chat'
                            : chat.type === 'contact'
                              ? 'Contact'
                              : chat.type.replace('_', ' ')}
                    </div>
                  </div>
                </div>

                <div className="flex items-center gap-1 shrink-0">
                  {isUnread ? (
                    <span className="text-[10px] bg-sky-500 text-white font-bold px-1.5 min-w-[20px] h-5 rounded-full flex items-center justify-center shadow-xs shadow-sky-500/30">
                      {chat.unread_count}
                    </span>
                  ) : null}
                  {isSelected && <Check className="w-3.5 h-3.5 text-primary" />}
                  {!isForum ? (
                    <ChevronRight className="w-3 h-3 text-muted-foreground/60 opacity-0 group-hover:opacity-100 transition-opacity" />
                  ) : (
                    <span className="h-5 w-5 shrink-0 flex items-center justify-center text-muted-foreground group-hover:text-foreground transition-colors">
                      {isTopicsLoading ? (
                        <Loader2 className="w-3.5 h-3.5 animate-spin text-primary" />
                      ) : isForumExpanded ? (
                        <ChevronDown className="w-3.5 h-3.5" />
                      ) : (
                        <ChevronRight className="w-3.5 h-3.5" />
                      )}
                    </span>
                  )}
                </div>
              </>
            );

            if (!isForum) {
              return (
                <button
                  key={chat.id}
                  type="button"
                  tabIndex={isGhost ? -1 : undefined}
                  onClick={() => handleOpenChat(chat)}
                  className={`group w-full text-left p-1.5 rounded-lg flex items-center justify-between gap-2 transition-colors cursor-pointer ${
                    isSelected
                      ? 'bg-primary/15 text-foreground border-l-2 border-primary shadow-2xs'
                      : isUnread
                        ? 'bg-sky-500/[0.08] hover:bg-sky-500/[0.14] border-l-2 border-sky-400/80 text-foreground'
                        : 'hover:bg-accent/50 text-muted-foreground hover:text-foreground'
                  }`}
                >
                  {rowInner}
                </button>
              );
            }

            return (
              <div key={chat.id} className="space-y-0.5">
                <button
                  type="button"
                  tabIndex={isGhost ? -1 : undefined}
                  onClick={() => toggleForumExpanded(chat)}
                  aria-expanded={isForumExpanded}
                  aria-label={`${chat.name}, forum group, ${isForumExpanded ? 'collapse' : 'show'} topics`}
                  className={`group w-full text-left p-1.5 rounded-lg flex items-center justify-between gap-2 transition-colors cursor-pointer ${
                    isSelected
                      ? 'bg-primary/15 text-foreground border-l-2 border-primary shadow-2xs'
                      : isUnread
                        ? 'bg-sky-500/[0.08] hover:bg-sky-500/[0.14] border-l-2 border-sky-400/80 text-foreground'
                        : 'hover:bg-accent/50 text-muted-foreground hover:text-foreground'
                  }`}
                >
                  {rowInner}
                </button>

                {isForumExpanded && (
                  <div
                    role="group"
                    aria-label={`Topics in ${chat.name}`}
                    className="ml-4 pl-2.5 border-l border-border/70 space-y-0.5 py-0.5"
                  >
                    <button
                      type="button"
                      tabIndex={isGhost ? -1 : undefined}
                      onClick={() => handleOpenTopic(chat, null, 'All Topics')}
                      className={`w-full text-left px-2 py-1 rounded-md flex items-center justify-between gap-2 text-[11px] transition-colors cursor-pointer ${
                        isSelected && (currentTopicForChat === null || currentTopicForChat === undefined)
                          ? 'bg-primary/15 text-primary font-semibold'
                          : 'text-muted-foreground hover:text-foreground hover:bg-accent/50'
                      }`}
                    >
                      <span className="flex items-center gap-1.5 min-w-0">
                        <Layers className="w-3 h-3 shrink-0 opacity-80" />
                        <span className="truncate">All Topics</span>
                      </span>
                    </button>

                    {isTopicsLoading && forumTopics.length === 0 ? (
                      <div className="px-2 py-1.5 text-[10px] text-muted-foreground flex items-center gap-1.5">
                        <Loader2 className="w-3 h-3 animate-spin text-primary" />
                        <span>Loading topics...</span>
                      </div>
                    ) : topicsError ? (
                      <div className="px-2 py-1 text-[10px] text-destructive flex items-center justify-between gap-2">
                        <span className="truncate">{topicsError}</span>
                        <button
                          type="button"
                          tabIndex={isGhost ? -1 : undefined}
                          onClick={() => void fetchForumTopics(chat.id, true)}
                          className="underline hover:opacity-80 shrink-0 cursor-pointer"
                        >
                          Retry
                        </button>
                      </div>
                    ) : forumTopics.length === 0 ? (
                      <div className="px-2 py-1 text-[10px] text-muted-foreground">
                        No topics found.
                      </div>
                    ) : (
                      forumTopics.map((topic) => {
                        const isTopicActive = isSelected && currentTopicForChat === topic.id;
                        const topicUnread = Number(topic.unread_count || 0);
                        return (
                          <button
                            key={topic.id}
                            type="button"
                            tabIndex={isGhost ? -1 : undefined}
                            onClick={() => handleOpenTopic(chat, topic.id, topic.title)}
                            className={`w-full text-left px-2 py-1 rounded-md flex items-center justify-between gap-2 text-[11px] transition-colors cursor-pointer ${
                              isTopicActive
                                ? 'bg-primary/15 text-primary font-semibold'
                                : topicUnread > 0
                                  ? 'text-foreground font-medium hover:bg-sky-500/[0.12]'
                                  : 'text-muted-foreground hover:text-foreground hover:bg-accent/50'
                            }`}
                          >
                            <span className="flex items-center gap-1.5 min-w-0">
                              <Hash className="w-3 h-3 shrink-0 opacity-75" />
                              <span className="truncate">{topic.title}</span>
                            </span>
                            {topicUnread > 0 && (
                              <span className="text-[9px] bg-sky-500 text-white font-bold px-1.5 min-w-[16px] h-4 rounded-full flex items-center justify-center shrink-0">
                                {topicUnread > 99 ? '99+' : topicUnread}
                              </span>
                            )}
                          </button>
                        );
                      })
                    )}
                  </div>
                )}
              </div>
            );
          })
        )}
      </div>
    </>
  );

  const isListGhost = Boolean(activeConversation);
  const isChatGhost = !activeConversation;

  const listPaneStyle: React.CSSProperties | undefined =
    isMorphing && morphState
      ? {
          width: `${morphState.listWidth}px`,
          opacity:
            morphState.direction === 'list-to-chat'
              ? morphState.phase === 'active'
                ? 0
                : 1
              : morphState.phase === 'active'
              ? 1
              : 0,
          transform:
            morphState.direction === 'chat-to-list'
              ? `translate3d(${morphState.phase === 'active' ? 0 : -8}px, 0, 0)`
              : 'translate3d(0, 0, 0)',
          transition:
            morphState.phase === 'active'
              ? morphState.direction === 'list-to-chat'
                ? `opacity ${DOCK_CROSSFADE_OUT_MS}ms ${DOCK_ANIM_EASE}`
                : `opacity ${DOCK_ANIM_MS}ms ${DOCK_ANIM_EASE}, transform ${DOCK_ANIM_MS}ms ${DOCK_ANIM_EASE}`
              : 'none',
          willChange: 'opacity, transform',
        }
      : undefined;

  const chatPaneStyle: React.CSSProperties | undefined =
    isMorphing && morphState
      ? {
          width: `${morphState.chatWidth}px`,
          opacity:
            morphState.direction === 'chat-to-list'
              ? morphState.phase === 'active'
                ? 0
                : 1
              : morphState.direction === 'list-to-chat'
              ? morphState.phase === 'active'
                ? 1
                : 0
              : 1,
          transform:
            morphState.direction === 'list-to-chat'
              ? `translate3d(${morphState.phase === 'active' ? 0 : -8}px, 0, 0)`
              : morphState.direction === 'chat-to-list'
              ? `translate3d(${morphState.phase === 'active' ? -8 : 0}px, 0, 0)`
              : 'translate3d(0, 0, 0)',
          transition:
            morphState.phase === 'active'
              ? morphState.direction === 'chat-to-list'
                ? `opacity ${DOCK_CROSSFADE_OUT_MS}ms ${DOCK_ANIM_EASE}, transform ${DOCK_ANIM_MS}ms ${DOCK_ANIM_EASE}`
                : morphState.direction === 'list-to-chat'
                ? `opacity ${DOCK_ANIM_MS}ms ${DOCK_ANIM_EASE}, transform ${DOCK_ANIM_MS}ms ${DOCK_ANIM_EASE}`
                : 'none'
              : 'none',
          willChange:
            morphState.direction === 'list-to-chat' || morphState.direction === 'chat-to-list'
              ? 'opacity, transform'
              : undefined,
        }
      : undefined;

  const railGhostExpanded = isMorphing && morphState ? morphState.railGhostExpanded : null;
  const isRailMorphing = railGhostExpanded !== null && morphState !== null;
  const targetRailWidth = isRailExpanded ? DOCK_RAIL_EXPANDED_WIDTH : DOCK_RAIL_COLLAPSED_WIDTH;

  return (
    <>
      {onClose && !isDesktop && (
        <div
          className={`fixed inset-0 bg-black/60 backdrop-blur-xs z-40 lg:hidden ${
            isClosing ? 'pointer-events-none' : ''
          }`}
          style={{
            opacity: mobileBackdropVisible ? 1 : 0,
            transition: prefersReducedMotion ? 'none' : `opacity ${DOCK_ANIM_MS}ms ${DOCK_ANIM_EASE}`,
            willChange: !mobileBackdropVisible || isClosing ? 'opacity' : undefined,
          }}
          onClick={onClose}
          aria-hidden="true"
        />
      )}

      {isPhoneModal && (
        <div
          className={`fixed inset-0 z-40 bg-black/55 backdrop-blur-sm ${
            modalOpenVisual ? '' : 'pointer-events-none'
          }`}
          style={{
            opacity: modalOpenVisual ? 1 : 0,
            transition: prefersReducedMotion ? 'none' : `opacity ${DOCK_ANIM_MS}ms ${DOCK_ANIM_EASE}`,
            willChange: 'opacity',
          }}
          aria-hidden="true"
        />
      )}

      <aside
        id="telegram-chat-dock"
        ref={asideRef}
        role={isMobileOverlay || isPhoneModal ? 'dialog' : undefined}
        aria-modal={isMobileOverlay || isPhoneModal ? 'true' : undefined}
        aria-hidden={isClosing ? 'true' : undefined}
        aria-label="Channels & Chats Drawer"
        inert={isClosing ? true : undefined}
        style={desktopInlineStyle}
        onClick={isPhoneModal ? () => setPhoneModalOpen(false) : undefined}
        className={`${
          isDesktop
            ? `${desktopWidthClasses} ${isMorphing ? 'relative z-30' : 'relative'}`
            : `fixed inset-y-0 left-0 z-50 w-[88vw] ${
                activeConversation && isRailExpanded ? 'max-w-[480px]' : 'max-w-[380px]'
              } p-0 bg-transparent shadow-none`
        } shrink-0 h-full flex flex-col min-h-0 ${
          isResizing ? 'select-none' : ''
        } ${isClosing ? 'pointer-events-none' : ''}`}
      >
        <div
          className={
            isPhoneModal
              ? 'flex items-center justify-center'
              : `relative h-full w-full ${!isDesktop ? 'p-2 bg-background/95 backdrop-blur-xl shadow-2xl' : ''}`
          }
          style={
            !isPhoneModal && !isFullySettled
              ? {
                  transform: slideVisible ? 'translate3d(0, 0, 0)' : 'translate3d(-100%, 0, 0)',
                  opacity: slideVisible ? 1 : 0,
                  transition: shouldSlideTransition
                    ? `transform ${DOCK_ANIM_MS}ms ${DOCK_ANIM_EASE}, opacity ${DOCK_ANIM_MS}ms ${DOCK_ANIM_EASE}`
                    : 'none',
                  willChange: !isFullySettled ? 'transform, opacity' : undefined,
                }
              : undefined
          }
        >
          <div
            ref={clipLayerRef}
            onClick={isPhoneModal ? (e) => e.stopPropagation() : undefined}
            style={
              isPhoneModal
                ? {
                    transform: modalOpenVisual ? 'scale(1)' : 'scale(0.95)',
                    opacity: modalOpenVisual ? 1 : 0,
                    transition: prefersReducedMotion
                      ? 'none'
                      : `transform ${DOCK_ANIM_MS}ms ${DOCK_ANIM_EASE}, opacity ${DOCK_ANIM_MS}ms ${DOCK_ANIM_EASE}`,
                    willChange: 'transform, opacity',
                  }
                : isMorphing && morphState
                ? {
                    width: `${morphState.stageWidth}px`,
                    clipPath: `inset(0px ${Math.max(0, morphState.stageWidth - currentEdgeWidth)}px 0px 0px round ${DOCK_BORDER_RADIUS_PX}px)`,
                    transition:
                      morphState.phase === 'active'
                        ? `clip-path ${DOCK_ANIM_MS}ms ${DOCK_ANIM_EASE}`
                        : 'none',
                    willChange: 'clip-path',
                  }
                : undefined
            }
            className={`flex flex-col min-h-0 ${
              isPhoneModal
                ? `relative h-[min(88vh,860px)] ${
                    activeConversation && isRailExpanded
                      ? 'w-[min(94vw,640px)] min-w-[460px]'
                      : 'aspect-[9/19.5] w-auto max-w-[94vw] min-w-[340px]'
                  } p-2.5 pt-2 space-y-1.5 rounded-[2rem] border-2 border-border/80 bg-card/95 backdrop-blur-xl shadow-2xl overflow-hidden`
                : isMorphing
                ? 'absolute inset-y-0 left-0 z-30 rounded-xl border-y border-l border-border/70 bg-card/85 backdrop-blur-xl shadow-xs'
                : 'relative h-full w-full p-2 space-y-1.5 rounded-xl border border-border/70 bg-card/85 backdrop-blur-xl shadow-xs'
            }`}
          >
            {isPhoneModal && (
              <div className="flex items-center justify-center pb-0.5 shrink-0" aria-hidden="true">
                <div className="w-16 h-1 rounded-full bg-muted-foreground/30" />
              </div>
            )}

            {isListVisibleInTree && (
              <div
                key="list-stage-pane"
                aria-hidden={isListGhost ? 'true' : undefined}
                inert={isListGhost ? true : undefined}
                style={listPaneStyle}
                className={
                  isMorphing
                    ? `absolute inset-y-0 left-0 p-2 flex flex-col min-h-0 space-y-1.5 ${
                        isListGhost ? 'pointer-events-none z-10' : 'z-20'
                      }`
                    : 'flex-1 min-h-0 flex flex-col space-y-1.5'
                }
              >
                {renderChannelListContent(isListGhost)}
              </div>
            )}

            {isChatVisibleInTree && shownConversation && (
              <div
                key="chat-stage-pane"
                aria-hidden={isChatGhost ? 'true' : undefined}
                inert={isChatGhost ? true : undefined}
                style={chatPaneStyle}
                className={
                  isMorphing
                    ? `absolute inset-y-0 left-0 p-2 flex gap-1.5 min-h-0 overflow-hidden ${
                        isChatGhost ? 'pointer-events-none z-10' : 'z-20'
                      }`
                    : 'flex-1 min-h-0 flex gap-1.5 overflow-hidden'
                }
              >
                {isRailMorphing ? (
                  <div
                    className="relative shrink-0 h-full overflow-visible"
                    style={{ width: `${targetRailWidth}px` }}
                  >
                    <div
                      className="absolute inset-y-0 left-0 z-20 pointer-events-none"
                      style={{
                        opacity: morphState.phase === 'active' ? 0 : 1,
                        transition:
                          morphState.phase === 'active'
                            ? `opacity ${DOCK_CROSSFADE_OUT_MS}ms ${DOCK_ANIM_EASE}`
                            : 'none',
                        willChange: 'opacity',
                      }}
                    >
                      {renderRailContent(railGhostExpanded, true)}
                    </div>
                    <div
                      className="h-full"
                      style={{
                        opacity: morphState.phase === 'active' ? 1 : 0,
                        transform: `translate3d(${
                          morphState.phase === 'active' ? 0 : isRailExpanded ? -8 : 8
                        }px, 0, 0)`,
                        transition:
                          morphState.phase === 'active'
                            ? `opacity ${DOCK_ANIM_MS}ms ${DOCK_ANIM_EASE}, transform ${DOCK_ANIM_MS}ms ${DOCK_ANIM_EASE}`
                            : 'none',
                        willChange: 'opacity, transform',
                      }}
                    >
                      {renderRailContent(isRailExpanded, isChatGhost)}
                    </div>
                  </div>
                ) : (
                  renderRailContent(isRailExpanded, isChatGhost)
                )}

                <div className="flex-1 min-w-0 min-h-0 flex flex-col">
                  <ErrorBoundary
                    compact
                    context={`Telegram Chat (${shownConversation.name})`}
                    onReset={closeChatView}
                  >
                    <DockedTelegramChat
                      key={`${String(shownConversation.id)}:${activeTopic?.chatId === String(shownConversation.id) ? (activeTopic.topicId ?? 'all') : 'all'}`}
                      chat={shownConversation}
                      topicId={activeTopic?.chatId === String(shownConversation.id) ? activeTopic.topicId : null}
                      topicTitle={activeTopic?.chatId === String(shownConversation.id) ? activeTopic.title : undefined}
                      allChats={chats}
                      showBackButton={false}
                      onBackToChats={closeChatView}
                      onClose={isMobileOverlay ? onClose : undefined}
                      onPlayVideo={onPlayVideo}
                      onPlayVlc={onPlayVlc}
                      onChatRead={handleChatRead}
                      onOpenTargetChat={(target, meta) => handleResolveAndOpen(target, false, meta)}
                      jumpToTarget={pendingJumpTarget}
                      isOpeningTarget={resolvingTarget}
                      isExpanded={modalOpenVisual}
                      onToggleExpand={() => {
                        const next = !modalOpenVisual;
                        setPhoneModalOpen(next);
                        if (next && customWidth !== null && customWidth < EXPANDED_DOCK_WIDTH) {
                          persistWidth(null);
                        }
                      }}
                      showExpandControl={isDesktop}
                    />
                  </ErrorBoundary>
                </div>
              </div>
            )}

            {isDesktop && !isPhoneModal && !isMorphing && (
              <div
                role="separator"
                tabIndex={0}
                aria-orientation="vertical"
                aria-label="Resize Telegram chat dock"
                aria-valuemin={effectiveMinDockWidth}
                aria-valuemax={MAX_DOCK_WIDTH}
                aria-valuenow={resolvedDesktopWidth ?? undefined}
                onPointerDown={handleResizePointerDown}
                onDoubleClick={() => {
                  setPhoneModalOpen(false);
                  persistWidth(null);
                }}
                onKeyDown={handleResizeKeyDown}
                title="Drag to resize chat dock (double-click to reset)"
                className="hidden lg:flex items-center justify-center absolute top-2 bottom-2 -right-2 w-2.5 cursor-col-resize group z-20 focus:outline-none"
              >
                <div
                  className={`w-0.5 h-10 rounded-full transition-all ${
                    isResizing
                      ? 'bg-sky-400 h-16 shadow-[0_0_8px_rgba(56,189,248,0.6)]'
                      : 'bg-border/60 group-hover:bg-sky-400/80 group-hover:h-14 group-focus-visible:bg-sky-400'
                  }`}
                />
              </div>
            )}
          </div>

          {isMorphing && morphState && (
            <div
              aria-hidden="true"
              style={{
                width: `${DOCK_BORDER_RADIUS_PX}px`,
                transform: `translate3d(${Math.max(0, currentEdgeWidth - DOCK_BORDER_RADIUS_PX)}px, 0, 0)`,
                transition:
                  morphState.phase === 'active'
                    ? `transform ${DOCK_ANIM_MS}ms ${DOCK_ANIM_EASE}`
                    : 'none',
                willChange: 'transform',
              }}
              className="pointer-events-none absolute inset-y-0 left-0 z-40 rounded-r-xl border-r border-border/70 shadow-[2px_0_10px_-3px_rgba(0,0,0,0.2)]"
            />
          )}
        </div>
      </aside>
    </>
  );
};
