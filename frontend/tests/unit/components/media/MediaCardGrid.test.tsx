import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { MediaCardGrid, MediaGridCard } from '@/components/media/MediaCardGrid';

describe('MediaCardGrid', () => {
  it('renders children with default and custom grid classes', () => {
    const { container, rerender } = render(
      <MediaCardGrid>
        <span>Child A</span>
      </MediaCardGrid>,
    );
    expect(container.firstElementChild?.className).toContain('grid-cols-1');
    expect(screen.getByText('Child A')).toBeInTheDocument();

    rerender(
      <MediaCardGrid className="custom-grid">
        <span>Child B</span>
      </MediaCardGrid>,
    );
    expect(container.firstElementChild?.className).toBe('custom-grid');
  });
});

describe('MediaGridCard', () => {
  it('renders content, badges, meta rows, and actions', () => {
    const onThumbClick = vi.fn();
    const onTitleClick = vi.fn();

    render(
      <MediaGridCard
        title="Dune"
        thumbUrl="/img/dune.jpg"
        fallback={<span>FB</span>}
        topLeftBadges={<span>1080p</span>}
        topRightBadges={<span>NEW</span>}
        bottomRightBadge={<span>2h 35m</span>}
        metaLeft="4.2 GB"
        metaRight="2026-12-30"
        extraMeta={<span>Cinema Chat</span>}
        topRightAction={<button type="button">Dismiss</button>}
        actions={<button type="button">Download</button>}
        onThumbClick={onThumbClick}
        onTitleClick={onTitleClick}
        playLabel="Play Dune"
      />,
    );

    expect(screen.getByText('1080p')).toBeInTheDocument();
    expect(screen.getByText('NEW')).toBeInTheDocument();
    expect(screen.getByText('2h 35m')).toBeInTheDocument();
    expect(screen.getByText('4.2 GB')).toBeInTheDocument();
    expect(screen.getByText('2026-12-30')).toBeInTheDocument();
    expect(screen.getByText('Cinema Chat')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Dismiss' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Download' })).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: 'Play Dune' }));
    expect(onThumbClick).toHaveBeenCalledTimes(1);

    fireEvent.click(screen.getByRole('button', { name: 'Dune' }));
    expect(onTitleClick).toHaveBeenCalledTimes(1);
  });

  it('hides broken thumbnail image on error', () => {
    const { container } = render(<MediaGridCard title="Broken" thumbUrl="/bad.jpg" />);
    const img = container.querySelector('img') as HTMLImageElement;
    fireEvent.error(img);
    expect(img).toHaveStyle({ display: 'none' });
  });

  it('renders custom hoverOverlay and applies selection/tone classes', () => {
    const { rerender } = render(
      <MediaGridCard
        title="Custom"
        hoverOverlay={<span>Custom Overlay</span>}
        selected
        selectionMode
        role="checkbox"
        ariaChecked
      />,
    );

    expect(screen.getByText('Custom Overlay')).toBeInTheDocument();
    const card = screen.getByRole('checkbox');
    expect(card.className).toContain('border-primary');
    expect(card.className).toContain('cursor-pointer');

    rerender(<MediaGridCard title="Muted" tone="muted" />);
    expect(screen.getByText('Muted').closest('.group')?.className).toContain('opacity-65');

    rerender(<MediaGridCard title="Upgraded" tone="upgraded" />);
    expect(screen.getByText('Upgraded').closest('.group')?.className).toContain('border-emerald-500/40');
  });
});
