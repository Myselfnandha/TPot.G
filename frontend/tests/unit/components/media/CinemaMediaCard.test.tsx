import { act, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { CinemaMediaCard } from '@/components/media/CinemaMediaCard';

describe('CinemaMediaCard', () => {
  beforeEach(() => {
    vi.useFakeTimers();
  });

  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
  });

  it('renders title, badges, fallback, progress bar, and actions', () => {
    render(
      <CinemaMediaCard
        title="Inception"
        titleAttr="Inception (2010)"
        fallback={<span data-testid="fallback">FB</span>}
        topLeftBadges={<span>4K</span>}
        topRightBadges={<span>HDR</span>}
        bottomLeftBadge={<span>Movie</span>}
        bottomRightBadge={<span>2h 28m</span>}
        progressPercent={85}
        extraMeta={<span>Sci-Fi</span>}
        actions={<button type="button">Play Now</button>}
        density="large"
      />,
    );

    expect(screen.getByText('Inception')).toHaveAttribute('title', 'Inception (2010)');
    expect(screen.getByTestId('fallback')).toBeInTheDocument();
    expect(screen.getByText('4K')).toBeInTheDocument();
    expect(screen.getByText('HDR')).toBeInTheDocument();
    expect(screen.getByText('Movie')).toBeInTheDocument();
    expect(screen.getByText('2h 28m')).toBeInTheDocument();
    expect(screen.getByText('Sci-Fi')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Play Now' })).toBeInTheDocument();

    const progressBar = screen.getByTitle('Watched: 85%');
    expect(progressBar).toHaveStyle({ width: '85%' });
    expect(progressBar.className).toContain('bg-emerald-400');
  });

  it('uses warning/info progress colors and clamps percent to 100', () => {
    const { rerender } = render(<CinemaMediaCard title="Show" progressPercent={50} />);
    expect(screen.getByTitle('Watched: 50%').className).toContain('bg-amber-400');

    rerender(<CinemaMediaCard title="Show" progressPercent={15} />);
    expect(screen.getByTitle('Watched: 15%').className).toContain('bg-sky-400');

    rerender(<CinemaMediaCard title="Show" progressPercent={140} progressTitle="Done" />);
    expect(screen.getByTitle('Done')).toHaveStyle({ width: '100%' });
  });

  it('wires thumb, title, hover, and capture click actions', () => {
    const onThumbClick = vi.fn();
    const onThumbKeyDown = vi.fn();
    const onTitleClick = vi.fn();
    const onHoverPrepare = vi.fn();
    const onClickCapture = vi.fn();

    render(
      <CinemaMediaCard
        title="Interstellar"
        onThumbClick={onThumbClick}
        onThumbKeyDown={onThumbKeyDown}
        onTitleClick={onTitleClick}
        onHoverPrepare={onHoverPrepare}
        onClickCapture={onClickCapture}
        dataDateGroup="today"
        dataFlipKey="card-1"
      />,
    );

    const thumbBtn = screen.getByRole('button', { name: 'Play Interstellar' });
    fireEvent.click(thumbBtn);
    expect(onThumbClick).toHaveBeenCalledTimes(1);

    fireEvent.keyDown(thumbBtn, { key: 'Enter' });
    expect(onThumbKeyDown).toHaveBeenCalledTimes(1);

    fireEvent.click(screen.getByRole('button', { name: 'Interstellar' }));
    expect(onTitleClick).toHaveBeenCalledTimes(1);

    const card = thumbBtn.closest('.cinema-media-card') as HTMLElement;
    expect(card).toHaveAttribute('data-date-group', 'today');
    expect(card).toHaveAttribute('data-flip-key', 'card-1');

    fireEvent.mouseEnter(card);
    expect(onHoverPrepare).toHaveBeenCalledTimes(1);
    expect(onClickCapture).toHaveBeenCalledTimes(2);
  });

  it('applies selection mode and tone classes', () => {
    const { rerender } = render(
      <CinemaMediaCard
        title="Selected Item"
        selectionMode
        selected
        role="checkbox"
        ariaChecked
        onThumbClick={vi.fn()}
      />,
    );

    const card = screen.getByRole('checkbox');
    expect(card).toHaveAttribute('aria-checked', 'true');
    expect(card.className).toContain('border-primary');
    expect(card.className).toContain('cursor-pointer');
    expect(screen.getByRole('button', { name: 'Toggle selection for Selected Item' })).toBeInTheDocument();

    rerender(<CinemaMediaCard title="Muted" tone="muted" />);
    expect(screen.getByText('Muted').closest('.cinema-media-card')?.className).toContain('opacity-65');

    rerender(<CinemaMediaCard title="Upgraded" tone="upgraded" />);
    expect(screen.getByText('Upgraded').closest('.cinema-media-card')?.className).toContain('border-emerald-500/40');
  });

  it('retries micro-thumbnails with fake timers until a full-size image loads', () => {
    const probes: Array<{
      src: string;
      naturalWidth: number;
      naturalHeight: number;
      onload: (() => void) | null;
      onerror: (() => void) | null;
    }> = [];

    class MockImage {
      decoding = '';
      naturalWidth = 0;
      naturalHeight = 0;
      onload: (() => void) | null = null;
      onerror: (() => void) | null = null;
      private _src = '';
      get src() {
        return this._src;
      }
      set src(value: string) {
        this._src = value;
      }
      constructor() {
        probes.push(this);
      }
    }
    vi.stubGlobal('Image', MockImage);

    const { container } = render(
      <CinemaMediaCard title="Micro Video" thumbUrl="/api/media/42/thumb" />,
    );
    const img = container.querySelector('img') as HTMLImageElement;
    Object.defineProperty(img, 'naturalWidth', { value: 40, configurable: true });
    Object.defineProperty(img, 'naturalHeight', { value: 40, configurable: true });

    fireEvent.load(img);

    // First retry scheduled at 4000ms
    act(() => {
      vi.advanceTimersByTime(4000);
    });
    expect(probes).toHaveLength(1);
    expect(probes[0].src).toBe('/api/media/42/thumb?tr=1');

    // First probe is still micro-thumb -> triggers second retry at +9000ms
    probes[0].naturalWidth = 64;
    probes[0].naturalHeight = 36;
    act(() => {
      probes[0].onload?.();
    });
    expect(container.querySelector('img')?.getAttribute('src')).toBe('/api/media/42/thumb?tr=1');

    act(() => {
      vi.advanceTimersByTime(9000);
    });
    expect(probes).toHaveLength(2);
    expect(probes[1].src).toBe('/api/media/42/thumb?tr=2');

    // Second probe is full-res -> updates src and stops scheduling further retries
    probes[1].naturalWidth = 640;
    probes[1].naturalHeight = 360;
    act(() => {
      probes[1].onload?.();
    });
    expect(container.querySelector('img')?.getAttribute('src')).toBe('/api/media/42/thumb?tr=2');

    act(() => {
      vi.advanceTimersByTime(20000);
    });
    expect(probes).toHaveLength(2);
  });

  it('hides failed thumb on error and retries retryable urls up to 3 times', () => {
    const probes: Array<{
      src: string;
      onerror: (() => void) | null;
    }> = [];

    class MockImage {
      decoding = '';
      naturalWidth = 0;
      naturalHeight = 0;
      onload: (() => void) | null = null;
      onerror: (() => void) | null = null;
      src = '';
      constructor() {
        probes.push(this);
      }
    }
    vi.stubGlobal('Image', MockImage);

    const { container } = render(
      <CinemaMediaCard title="Broken Video" thumbUrl="/stream/99/thumb?token=abc" />,
    );
    const img = container.querySelector('img') as HTMLImageElement;
    fireEvent.error(img);
    expect(img).toHaveStyle({ display: 'none' });

    act(() => {
      vi.advanceTimersByTime(4000);
    });
    expect(probes[0].src).toBe('/stream/99/thumb?token=abc&tr=1');
    act(() => {
      probes[0].onerror?.();
    });

    act(() => {
      vi.advanceTimersByTime(9000);
    });
    expect(probes[1].src).toBe('/stream/99/thumb?token=abc&tr=2');
    act(() => {
      probes[1].onerror?.();
    });

    act(() => {
      vi.advanceTimersByTime(18000);
    });
    expect(probes[2].src).toBe('/stream/99/thumb?token=abc&tr=3');
    act(() => {
      probes[2].onerror?.();
    });

    act(() => {
      vi.advanceTimersByTime(30000);
    });
    expect(probes).toHaveLength(3);
  });

  it('does not retry non-retryable data URLs', () => {
    const imageSpy = vi.fn();
    vi.stubGlobal('Image', imageSpy);

    const { container } = render(
      <CinemaMediaCard title="Inline Data" thumbUrl="data:image/png;base64,abc" />,
    );
    const img = container.querySelector('img') as HTMLImageElement;
    fireEvent.error(img);

    act(() => {
      vi.advanceTimersByTime(30000);
    });
    expect(imageSpy).not.toHaveBeenCalled();
  });
});
