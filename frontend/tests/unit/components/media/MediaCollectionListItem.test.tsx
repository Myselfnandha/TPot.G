import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { MediaCollectionListItem } from '@/components/media/MediaCollectionListItem';

describe('MediaCollectionListItem', () => {
  it('renders title, filtered metaParts, accentDate, statusIndicator, and extra', () => {
    const onClick = vi.fn();
    render(
      <MediaCollectionListItem
        selected={false}
        onClick={onClick}
        title="Severance"
        titleAttr="Severance (Series)"
        metaParts={['2 Seasons', null, '', false, '19 Episodes']}
        accentDate="Dec 30"
        statusIndicator={<span>LIVE</span>}
        extra={<span>Cinema</span>}
        thumbUrl="/img/sev.jpg"
        fallback={<span>SV</span>}
      />,
    );

    const btn = screen.getByRole('button');
    expect(btn).toHaveAttribute('title', 'Severance (Series)');
    expect(btn).toHaveAttribute('aria-pressed', 'false');
    expect(screen.getByText('2 Seasons')).toBeInTheDocument();
    expect(screen.getByText('19 Episodes')).toBeInTheDocument();
    expect(screen.getByText('Dec 30')).toBeInTheDocument();
    expect(screen.getByText('LIVE')).toBeInTheDocument();
    expect(screen.getByText('Cinema')).toBeInTheDocument();

    fireEvent.click(btn);
    expect(onClick).toHaveBeenCalledTimes(1);
  });

  it('hides thumbnail on error revealing fallback', () => {
    const { container } = render(
      <MediaCollectionListItem
        selected={false}
        onClick={vi.fn()}
        title="Fallback Test"
        thumbUrl="/missing.jpg"
        fallback={<span>FT</span>}
      />,
    );

    const img = container.querySelector('img') as HTMLImageElement;
    fireEvent.error(img);
    expect(img).toHaveStyle({ display: 'none' });
    expect(screen.getByText('FT')).toBeInTheDocument();
  });

  it('applies distinct classes for selected, highlighted, and highlighted + selected glow', () => {
    const { rerender } = render(
      <MediaCollectionListItem selected onClick={vi.fn()} title="Item" />,
    );
    let btn = screen.getByRole('button');
    expect(btn).toHaveAttribute('aria-pressed', 'true');
    expect(btn.className).toContain('border-primary');
    expect(btn.className).toContain('ring-1');

    rerender(
      <MediaCollectionListItem selected={false} highlighted onClick={vi.fn()} title="Item" />,
    );
    btn = screen.getByRole('button');
    expect(btn).toHaveAttribute('aria-pressed', 'false');
    expect(btn.className).toContain('border-emerald-500/75');
    expect(btn.className).toContain('shadow-[0_0_14px_rgba(16,185,129,0.28)]');

    rerender(
      <MediaCollectionListItem selected highlighted onClick={vi.fn()} title="Item" />,
    );
    btn = screen.getByRole('button');
    expect(btn).toHaveAttribute('aria-pressed', 'true');
    expect(btn.className).toContain('border-emerald-500');
    expect(btn.className).toContain('ring-2');
    expect(btn.className).toContain('shadow-[0_0_18px_rgba(16,185,129,0.36)]');
  });
});
