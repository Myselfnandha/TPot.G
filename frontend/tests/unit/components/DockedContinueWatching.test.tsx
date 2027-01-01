import { fireEvent, render, screen } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { ContinueWatchingItem } from '@/types';
import { DockedContinueWatching } from '@/components/DockedContinueWatching';

const prewarmMock = vi.hoisted(() => ({
  schedulePrewarm: vi.fn(),
}));

const mediaQueryMock = vi.hoisted(() => ({
  useMediaQuery: vi.fn(),
}));

vi.mock('@/services/prewarm', () => ({
  schedulePrewarm: prewarmMock.schedulePrewarm,
}));

vi.mock('@/lib/useMediaQuery', () => ({
  useMediaQuery: mediaQueryMock.useMediaQuery,
}));

const sampleItem: ContinueWatchingItem = {
  chat_id: -1001,
  message_id: 77,
  filename: 'My.Show.S01E02.1080p.mkv',
  playback_seconds: 120,
  total_seconds: 600,
  percent: 20,
};

describe('DockedContinueWatching', () => {
  beforeEach(() => {
    prewarmMock.schedulePrewarm.mockReset();
    mediaQueryMock.useMediaQuery.mockReturnValue(true);
  });

  it('renders empty state when there are no items', () => {
    render(
      <DockedContinueWatching
        items={[]}
        onPlay={vi.fn()}
        onRemove={vi.fn()}
      />,
    );

    expect(screen.getByText('Continue Watching')).toBeInTheDocument();
    expect(screen.getByText('0')).toBeInTheDocument();
    expect(screen.getByText('No Active Playback')).toBeInTheDocument();
  });

  it('renders items, prewarms on hover/focus/click, and calls onPlay and onRemove', () => {
    const onPlay = vi.fn();
    const onRemove = vi.fn();

    render(
      <DockedContinueWatching
        items={[sampleItem]}
        onPlay={onPlay}
        onRemove={onRemove}
      />,
    );

    expect(screen.getByText('1')).toBeInTheDocument();
    expect(screen.getByText('20%')).toBeInTheDocument();

    const playBtn = screen.getByTitle(/Click to resume/i);
    fireEvent.mouseEnter(playBtn);
    expect(prewarmMock.schedulePrewarm).toHaveBeenCalledWith(-1001, 77, 'medium');

    fireEvent.click(playBtn);
    expect(prewarmMock.schedulePrewarm).toHaveBeenCalledWith(-1001, 77, 'critical');
    expect(onPlay).toHaveBeenCalledWith(sampleItem);

    fireEvent.click(screen.getByTitle('Dismiss from history'));
    expect(onRemove).toHaveBeenCalledWith(sampleItem);
  });

  it('acts as modal dialog on mobile overlay and closes on Escape or close button', () => {
    mediaQueryMock.useMediaQuery.mockReturnValue(false);
    const onClose = vi.fn();

    render(
      <DockedContinueWatching
        items={[sampleItem]}
        onPlay={vi.fn()}
        onRemove={vi.fn()}
        onClose={onClose}
      />,
    );

    const dialog = screen.getByRole('dialog', { name: 'Continue Watching Drawer' });
    expect(dialog).toHaveAttribute('aria-modal', 'true');

    fireEvent.keyDown(window, { key: 'Escape' });
    expect(onClose).toHaveBeenCalledTimes(1);

    fireEvent.click(screen.getByRole('button', { name: 'Close Continue Watching Dock' }));
    expect(onClose).toHaveBeenCalledTimes(2);
  });
});
