import { render, screen } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { ChatItem } from '@/types';

const appState = vi.hoisted(() => ({
  selectedChat: { id: 'all', name: 'All Chats', type: 'channel' } as ChatItem,
  setSelectedChat: vi.fn(),
  addToast: vi.fn(),
  v3User: { authenticated: true },
}));

const apiMock = vi.hoisted(() => ({
  getContinueWatching: vi.fn().mockResolvedValue([]),
  getCinemaVideos: vi.fn().mockResolvedValue({ videos: [], has_more: false }),
  getLibraryShows: vi.fn().mockResolvedValue({ shows: [] }),
  getLibraryShowEpisodes: vi.fn().mockResolvedValue({ episodes: [] }),
  getLibrary: vi.fn().mockResolvedValue({ videos: [], has_more: false }),
  getLibraryStatus: vi.fn().mockResolvedValue({ total_indexed: 0 }),
  pauseLibrarySync: vi.fn().mockResolvedValue({ paused: true }),
  resumeLibrarySync: vi.fn().mockResolvedValue({ paused: false }),
  triggerLibraryScan: vi.fn().mockResolvedValue({}),
  getSeriesTrackerState: vi.fn().mockResolvedValue({ rules: [], detections: [] }),
  getStoredToken: vi.fn(() => ''),
  removeContinueWatching: vi.fn().mockResolvedValue({}),
}));

const socketMock = vi.hoisted(() => ({
  on: vi.fn(() => () => {}),
  off: vi.fn(),
  emit: vi.fn(),
  connect: vi.fn(),
  onSeriesTrackerUpdate: vi.fn(() => () => {}),
  onCinemaUpdate: vi.fn(() => () => {}),
  onMediaIndexProgress: vi.fn(() => () => {}),
  onSyncRecovery: vi.fn(() => () => {}),
  onContinueWatchingUpdate: vi.fn(() => () => {}),
}));

vi.mock('@/context/AppContext', () => ({
  useApp: () => appState,
}));

vi.mock('@/services/api', () => ({
  api: apiMock,
  toContextualError: (err: unknown) => ({ title: 'Error', message: String(err) }),
}));

vi.mock('@/services/socket', () => ({
  socketService: socketMock,
}));

vi.mock('@/services/prewarm', () => ({
  cancelPendingPrewarm: vi.fn(),
  schedulePrewarm: vi.fn(),
}));

vi.mock('@/lib/useMediaQuery', () => ({
  useMediaQuery: () => true,
}));

vi.mock('@/components/DockedChannelPicker', () => ({
  DockedChannelPicker: () => <div data-testid="mock-channel-picker" />,
}));

vi.mock('@/components/DockedContinueWatching', () => ({
  DockedContinueWatching: () => <div data-testid="mock-continue-watching" />,
}));

vi.mock('@/components/VideoPlayerModal', () => ({
  VideoPlayerModal: () => <div data-testid="mock-video-player" />,
}));

vi.mock('@/components/ChatPickerModal', () => ({
  ChatPickerModal: () => null,
}));

vi.mock('@/components/MobileQrModal', () => ({
  MobileQrModal: () => null,
}));

import { CinemaView } from '@/views/CinemaView';

describe('CinemaView', () => {
  beforeEach(() => {
    localStorage.clear();
    sessionStorage.clear();
    localStorage.setItem('tg_selected_chat', JSON.stringify({ id: -100999, name: 'Saved Channel', type: 'channel' }));
    appState.selectedChat = { id: -100999, name: 'Saved Channel', type: 'channel' };
    apiMock.getCinemaVideos.mockClear();
  });

  it('shows initial "Select a Chat" empty state without auto-loading saved tg_selected_chat', () => {
    render(<CinemaView />);

    expect(screen.getByText('Select a Chat')).toBeInTheDocument();
    expect(apiMock.getCinemaVideos).not.toHaveBeenCalled();
  });
});
