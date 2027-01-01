import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { SnifferFeedItem } from '@/types';
import { SnifferView } from '@/views/SnifferView';

const apiMock = vi.hoisted(() => ({
  getSnifferStatus: vi.fn(),
  getSnifferFeed: vi.fn(),
  addWatchedChannel: vi.fn(),
  removeWatchedChannel: vi.fn(),
  scanSnifferChats: vi.fn(),
  triggerFdmDownload: vi.fn(),
  clearSnifferFeed: vi.fn(),
}));

let feedListener: ((item: SnifferFeedItem) => void) | null = null;

const socketMock = vi.hoisted(() => ({
  onSnifferFeed: vi.fn((cb: (item: SnifferFeedItem) => void) => {
    feedListener = cb;
    return () => {
      feedListener = null;
    };
  }),
}));

const appMock = vi.hoisted(() => ({
  addToast: vi.fn(),
}));

vi.mock('@/services/api', () => ({
  api: apiMock,
  toContextualError: (e: unknown, title = 'Error') => ({
    title,
    message: e instanceof Error ? e.message : String(e),
  }),
}));

vi.mock('@/services/socket', () => ({
  socketService: socketMock,
}));

vi.mock('@/context/AppContext', () => ({
  useApp: () => appMock,
}));

vi.mock('@/components/SeriesWatchlistPanel', () => ({
  SeriesWatchlistPanel: ({
    snifferHeaderSlot,
    snifferDrawerSlot,
  }: {
    snifferHeaderSlot?: React.ReactNode;
    snifferDrawerSlot?: React.ReactNode;
  }) => (
    <div data-testid="mock-watchlist-panel">
      <div>{snifferHeaderSlot}</div>
      <div>{snifferDrawerSlot}</div>
    </div>
  ),
}));

vi.mock('@/components/ChatPickerModal', () => ({
  ChatPickerModal: () => null,
}));

vi.mock('@/components/VideoPlayerModal', () => ({
  VideoPlayerModal: () => null,
}));

const sampleFeed: SnifferFeedItem[] = [
  {
    id: 'feed-1',
    chat_id: -1001,
    chat_title: 'Releases Ch',
    message_id: 101,
    filename: 'Show.S01E01.1080p.mkv',
    size: 500_000_000,
    size_formatted: '476.8 MB',
    date: '2026-12-31T10:00:00Z',
  },
];

describe('SnifferView', () => {
  beforeEach(() => {
    localStorage.clear();
    feedListener = null;
    Object.values(apiMock).forEach((fn) => fn.mockReset());
    socketMock.onSnifferFeed.mockClear();
    appMock.addToast.mockReset();

    apiMock.getSnifferStatus.mockResolvedValue({
      active_channels: ['@releases_ch'],
      detected_managers: { fdm: '/usr/bin/fdm' },
    });
    apiMock.getSnifferFeed.mockResolvedValue(sampleFeed);
    apiMock.addWatchedChannel.mockResolvedValue({ status: 'ok' });
    apiMock.removeWatchedChannel.mockResolvedValue({ status: 'ok' });
    apiMock.scanSnifferChats.mockResolvedValue({ scanned_channels: 1, processed: 1 });
  });

  it('loads sniffer status and expands the channel drawer with detections', async () => {
    render(<SnifferView />);

    await waitFor(() => {
      expect(apiMock.getSnifferStatus).toHaveBeenCalled();
      expect(apiMock.getSnifferFeed).toHaveBeenCalled();
      expect(screen.getByText('1 ch')).toBeInTheDocument();
    });

    const toggle = screen.getByRole('button', { name: /Listening/i });
    expect(toggle).toHaveAttribute('aria-expanded', 'false');
    fireEvent.click(toggle);
    expect(toggle).toHaveAttribute('aria-expanded', 'true');

    expect(screen.getByText('@releases_ch')).toBeInTheDocument();
    expect(screen.getByText('Show.S01E01.1080p.mkv')).toBeInTheDocument();
    expect(screen.getByText('1 match')).toBeInTheDocument();
  });

  it('adds a channel manually from the drawer and scans it', async () => {
    render(<SnifferView />);

    await waitFor(() => {
      expect(screen.getByText('1 ch')).toBeInTheDocument();
    });

    fireEvent.click(screen.getByRole('button', { name: /Listening/i }));
    fireEvent.change(screen.getByLabelText('Channel username or ID'), {
      target: { value: '@movies_feed' },
    });
    fireEvent.click(screen.getByRole('button', { name: 'Add' }));

    await waitFor(() => {
      expect(apiMock.addWatchedChannel).toHaveBeenCalledWith('@movies_feed');
      expect(apiMock.scanSnifferChats).toHaveBeenCalledWith('@movies_feed', 25);
    });
  });

  it('renders docked mode and appends incoming socket feed items', async () => {
    render(<SnifferView isDocked />);

    await waitFor(() => {
      expect(screen.getByTitle('Show.S01E01.1080p.mkv')).toBeInTheDocument();
    });

    expect(feedListener).not.toBeNull();
    act(() => {
      feedListener?.({
        id: 'feed-2',
        chat_id: -1001,
        chat_title: 'Releases Ch',
        message_id: 102,
        filename: 'Movie.2026.mkv',
        size: 1_000_000,
        size_formatted: '1 MB',
        date: '2026-12-31T12:00:00Z',
      });
    });

    expect(screen.getByTitle('Movie.2026.mkv')).toBeInTheDocument();
    expect(appMock.addToast).toHaveBeenCalledWith(
      expect.objectContaining({ title: 'New Media Sniffed' }),
    );
  });
});
