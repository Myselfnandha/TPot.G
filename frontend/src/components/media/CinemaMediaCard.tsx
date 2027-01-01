import React, { useCallback, useEffect, useRef, useState } from 'react';
import { Clapperboard } from 'lucide-react';
import { CINEMA_CARD_DENSITY_STYLES } from './cinemaCardStyles';

const THUMB_RETRY_DELAYS_MS = [4000, 9000, 18000] as const;

function isRetryableThumbUrl(url?: string): boolean {
  if (!url) return false;
  const trimmed = url.trim();
  if (!trimmed || /^(data|blob):/i.test(trimmed)) return false;
  const pathPart = trimmed.split(/[?#]/, 1)[0];
  return /(?:^|\/)(?:stream|api)\/.+\/thumb$/i.test(pathPart);
}

function withRetryParam(url: string, attempt: number): string {
  const hashIdx = url.indexOf('#');
  const base = hashIdx >= 0 ? url.slice(0, hashIdx) : url;
  const hash = hashIdx >= 0 ? url.slice(hashIdx) : '';
  const qIdx = base.indexOf('?');
  if (qIdx < 0) return `${base}?tr=${attempt}${hash}`;
  const path = base.slice(0, qIdx);
  const params = new URLSearchParams(base.slice(qIdx + 1));
  params.set('tr', String(attempt));
  return `${path}?${params.toString()}${hash}`;
}

function isMicroThumb(img: HTMLImageElement): boolean {
  return img.naturalWidth > 0 && img.naturalWidth <= 100 && img.naturalHeight <= 100;
}

export type CinemaCardDensity = 'large' | 'dense' | 'fit';

export interface CinemaMediaCardProps {
  thumbUrl?: string;
  fallback?: React.ReactNode;
  topLeftBadges?: React.ReactNode;
  topRightBadges?: React.ReactNode;
  bottomLeftBadge?: React.ReactNode;
  bottomRightBadge?: React.ReactNode;
  /** Optional watch progress percent (0-100) rendered as a bottom bar on thumbnail. */
  progressPercent?: number;
  progressTitle?: string;
  /** Optional custom hover overlay on the thumbnail. */
  hoverOverlay?: React.ReactNode;
  onThumbClick?: () => void;
  thumbAriaLabel?: string;
  onThumbKeyDown?: React.KeyboardEventHandler<HTMLDivElement>;
  title: string;
  titleAttr?: string;
  onTitleClick?: () => void;
  /** Optional extra content rendered directly below the title (e.g. Cinema all-chats badges). */
  extraMeta?: React.ReactNode;
  /** Bottom action row buttons. */
  actions?: React.ReactNode;
  density?: CinemaCardDensity;
  tone?: 'default' | 'muted' | 'upgraded';
  selected?: boolean;
  selectionMode?: boolean;
  dataDateGroup?: string;
  dataFlipKey?: string;
  role?: React.AriaRole;
  ariaChecked?: boolean;
  onClickCapture?: React.MouseEventHandler<HTMLDivElement>;
  onHoverPrepare?: () => void;
  style?: React.CSSProperties;
  className?: string;
}

/**
 * Unified media card matching CinemaView's exact visual design tokens:
 * edge-to-edge 16:9 thumbnail, gradient/hover overlays, corner badges,
 * optional watch progress bar, and density-aware body/action layout.
 */
export function CinemaMediaCard({
  thumbUrl,
  fallback,
  topLeftBadges,
  topRightBadges,
  bottomLeftBadge,
  bottomRightBadge,
  progressPercent,
  progressTitle,
  hoverOverlay,
  onThumbClick,
  thumbAriaLabel,
  onThumbKeyDown,
  title,
  titleAttr,
  onTitleClick,
  extraMeta,
  actions,
  density = 'dense',
  tone = 'default',
  selected = false,
  selectionMode = false,
  dataDateGroup,
  dataFlipKey,
  role,
  ariaChecked,
  onClickCapture,
  onHoverPrepare,
  style,
  className = '',
}: CinemaMediaCardProps): React.ReactElement {
  const cardDensity = CINEMA_CARD_DENSITY_STYLES[density] ?? CINEMA_CARD_DENSITY_STYLES.dense;

  const [thumbOverride, setThumbOverride] = useState<{
    baseUrl: string;
    src: string;
    failed: boolean;
  } | null>(null);
  const thumbUrlRef = useRef<string | undefined>(thumbUrl);
  const retryAttemptRef = useRef(0);
  const retryTimerRef = useRef<number | null>(null);
  const retryImgRef = useRef<HTMLImageElement | null>(null);
  const retryGenRef = useRef(0);

  const cancelPendingRetry = useCallback(() => {
    if (retryTimerRef.current !== null) {
      window.clearTimeout(retryTimerRef.current);
      retryTimerRef.current = null;
    }
    if (retryImgRef.current) {
      retryImgRef.current.onload = null;
      retryImgRef.current.onerror = null;
      retryImgRef.current = null;
    }
  }, []);

  useEffect(() => {
    thumbUrlRef.current = thumbUrl;
    retryAttemptRef.current = 0;
    retryGenRef.current += 1;
    cancelPendingRetry();
    return () => {
      retryGenRef.current += 1;
      cancelPendingRetry();
    };
  }, [thumbUrl, cancelPendingRetry]);

  const scheduleThumbRetry = useCallback((baseUrl: string) => {
    if (!isRetryableThumbUrl(baseUrl)) return;
    if (thumbUrlRef.current !== baseUrl) return;
    if (retryTimerRef.current !== null || retryImgRef.current !== null) return;

    const queueNext = () => {
      const nextAttempt = retryAttemptRef.current + 1;
      if (nextAttempt > THUMB_RETRY_DELAYS_MS.length) return;
      retryAttemptRef.current = nextAttempt;
      const delayMs = THUMB_RETRY_DELAYS_MS[nextAttempt - 1];
      const gen = retryGenRef.current;

      retryTimerRef.current = window.setTimeout(() => {
        retryTimerRef.current = null;
        if (retryGenRef.current !== gen || thumbUrlRef.current !== baseUrl) return;

        const probeUrl = withRetryParam(baseUrl, nextAttempt);
        const probe = new Image();
        probe.decoding = 'async';
        retryImgRef.current = probe;

        probe.onload = () => {
          if (retryImgRef.current === probe) {
            probe.onload = null;
            probe.onerror = null;
            retryImgRef.current = null;
          }
          if (retryGenRef.current !== gen || thumbUrlRef.current !== baseUrl) return;

          const micro = isMicroThumb(probe);
          setThumbOverride({ baseUrl, src: probeUrl, failed: false });
          if (micro) {
            queueNext();
          }
        };

        probe.onerror = () => {
          if (retryImgRef.current === probe) {
            probe.onload = null;
            probe.onerror = null;
            retryImgRef.current = null;
          }
          if (retryGenRef.current !== gen || thumbUrlRef.current !== baseUrl) return;
          queueNext();
        };

        probe.src = probeUrl;
      }, delayMs);
    };

    queueNext();
  }, []);

  const activeOverride =
    thumbOverride && thumbOverride.baseUrl === thumbUrl ? thumbOverride : null;
  const displaySrc = thumbUrl ? (activeOverride?.src ?? thumbUrl) : undefined;
  const isThumbHidden = Boolean(activeOverride?.failed);

  const toneBorderClass = selected
    ? 'border-primary ring-2 ring-primary/40 bg-primary/10'
    : selectionMode
      ? 'border-border/80 hover:border-primary/70 hover:bg-primary/5'
      : tone === 'muted'
        ? 'border-border/40 bg-card/60 hover:border-border/60 opacity-65'
        : tone === 'upgraded'
          ? 'border-emerald-500/40 bg-emerald-500/5 hover:border-emerald-500/60'
          : 'border-border/70 hover:border-primary/50';

  const isThumbInteractive = Boolean(onThumbClick || onThumbKeyDown);
  const clampedProgress =
    typeof progressPercent === 'number' && progressPercent > 0
      ? Math.min(100, progressPercent)
      : 0;
  const progressColor =
    clampedProgress >= 80
      ? 'bg-emerald-400'
      : clampedProgress >= 40
        ? 'bg-amber-400'
        : 'bg-sky-400';

  return (
    <div
      data-date-group={dataDateGroup}
      data-flip-key={dataFlipKey}
      onClickCapture={onClickCapture}
      onMouseEnter={onHoverPrepare}
      onFocus={onHoverPrepare}
      role={role}
      aria-checked={ariaChecked}
      style={{ contain: 'layout style paint', ...style }}
      className={`group relative rounded-2xl border bg-card/95 overflow-hidden shadow-xs transition-colors duration-150 ease-out flex flex-col justify-between cinema-media-card ${
        selectionMode ? 'cursor-pointer select-none' : ''
      } ${toneBorderClass} ${className}`.trim()}
    >
      <div className="relative shrink-0">
        <div
          role={isThumbInteractive ? 'button' : undefined}
          tabIndex={isThumbInteractive ? 0 : undefined}
          aria-label={
            isThumbInteractive
              ? thumbAriaLabel ?? (selectionMode ? `Toggle selection for ${title}` : `Play ${title}`)
              : undefined
          }
          onKeyDown={onThumbKeyDown}
          onClick={onThumbClick}
          className={`relative aspect-video bg-zinc-950/90 overflow-hidden flex items-center justify-center focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary${
            onThumbClick ? ' cursor-pointer' : ''
          }`}
        >
          <div className="absolute inset-0 flex items-center justify-center bg-gradient-to-br from-zinc-900 via-zinc-950 to-zinc-900 pointer-events-none z-0">
            {fallback ?? <Clapperboard className="w-8 h-8 text-primary/30" />}
          </div>

          {displaySrc && (
            <img
              key={thumbUrl}
              src={displaySrc}
              alt=""
              aria-hidden="true"
              loading="lazy"
              decoding="async"
              style={isThumbHidden ? { display: 'none' } : undefined}
              className="relative z-[1] w-full h-full object-cover transition-transform duration-300 group-hover:scale-105"
              onLoad={(e) => {
                if (thumbUrl && isMicroThumb(e.currentTarget)) {
                  scheduleThumbRetry(thumbUrl);
                }
              }}
              onError={() => {
                if (!thumbUrl) return;
                if (!activeOverride) {
                  setThumbOverride({ baseUrl: thumbUrl, src: thumbUrl, failed: true });
                }
                scheduleThumbRetry(thumbUrl);
              }}
            />
          )}

          <div className="absolute inset-0 bg-gradient-to-t from-black/85 via-black/20 to-transparent pointer-events-none z-10" />
          <div className="absolute inset-0 bg-black/50 opacity-0 group-hover:opacity-100 transition-opacity pointer-events-none z-20" />

          {hoverOverlay}

          {(bottomLeftBadge || bottomRightBadge) && (
            <div className="absolute bottom-2.5 left-2.5 right-2.5 text-[10px] flex items-center justify-between z-20">
              {bottomLeftBadge ?? <span />}
              {bottomRightBadge}
            </div>
          )}

          {clampedProgress > 0 && (
            <div className="absolute bottom-0 left-0 right-0 h-1.5 bg-black/70 z-20 overflow-hidden">
              <div
                className={`${progressColor} h-full rounded-r transition-[width] duration-150 ease-out`}
                style={{ width: `${Math.max(5, clampedProgress)}%` }}
                title={progressTitle ?? `Watched: ${Math.round(clampedProgress)}%`}
              />
            </div>
          )}
        </div>

        {(topLeftBadges || topRightBadges) && (
          <div className="absolute top-2.5 left-2.5 right-2.5 flex items-center justify-between gap-1.5 z-40 pointer-events-none">
            <div className="flex items-center gap-1 flex-wrap min-w-0 pointer-events-auto">
              {topLeftBadges}
            </div>
            {topRightBadges && (
              <div className="flex items-center gap-1 shrink-0 pointer-events-none">
                {topRightBadges}
              </div>
            )}
          </div>
        )}
      </div>

      <div className={`${cardDensity.body} flex-1 flex flex-col justify-between`}>
        <div>
          <div className="flex items-center justify-between gap-1.5 min-w-0">
            {onTitleClick ? (
              <button
                type="button"
                className={`text-left ${cardDensity.title} font-semibold text-foreground line-clamp-1 leading-tight hover:text-primary transition-colors cursor-pointer min-w-0 flex-1 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary rounded-sm`}
                title={titleAttr ?? title}
                onClick={onTitleClick}
              >
                {title}
              </button>
            ) : (
              <div
                className={`text-left ${cardDensity.title} font-semibold text-foreground line-clamp-1 leading-tight min-w-0 flex-1`}
                title={titleAttr ?? title}
              >
                {title}
              </div>
            )}
          </div>
          {extraMeta}
        </div>

        {actions && (
          <div className={`flex items-center ${cardDensity.actionRow} border-t border-border/40`}>
            {actions}
          </div>
        )}
      </div>
    </div>
  );
}
