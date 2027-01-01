import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { SeriesTrackerStatus, TrackedSeriesRule } from '@/types';

const apiMock = vi.hoisted(() => ({
  getSeriesTrackerState: vi.fn(),
  getContinueWatching: vi.fn().mockResolvedValue([]),
  getDiscoveryConfig: vi.fn().mockResolvedValue({ enabled: false, bots: [] }),
  getDiscoveryBots: vi.fn().mockResolvedValue({ bots: [] }),
  getShowDiscoveryStatus: vi.fn().mockResolvedValue({ items: [] }),
  updateDiscoveryConfig: vi.fn().mockResolvedValue({}),
  runShowDiscovery: vi.fn().mockResolvedValue({}),
  getStoredToken: vi.fn(() => ''),
  lookupShowMetadata: vi.fn().mockResolvedValue({ results: [] }),
  updateSeriesRule: vi.fn().mockResolvedValue({}),
  upsertSeriesRule: vi.fn().mockResolvedValue({}),
  scanSeriesNow: vi.fn().mockResolvedValue({}),
  deleteSeriesRule: vi.fn().mockResolvedValue({}),
  triggerSeriesDetectionAction: vi.fn().mockResolvedValue({}),
  deleteSeriesDetection: vi.fn().mockResolvedValue({}),
  markSeriesRuleWatched: vi.fn().mockResolvedValue({}),
  markSeriesSeasonWatched: vi.fn().mockResolvedValue({}),
  endSeriesSeason: vi.fn().mockResolvedValue({}),
  clearWatchedSeriesDetections: vi.fn().mockResolvedValue({}),
  launchVlc: vi.fn().mockResolvedValue({}),
  selectDetectionVariant: vi.fn().mockResolvedValue({}),
  launchVlcBatch: vi.fn().mockResolvedValue({}),
}));

const socketMock = vi.hoisted(() => ({
  on: vi.fn(() => () => {}),
  off: vi.fn(),
  emit: vi.fn(),
  onSeriesEpisode: vi.fn(() => () => {}),
  onSeriesTrackerUpdate: vi.fn(() => () => {}),
}));

vi.mock('@/context/AppContext', () => ({
  useApp: () => ({ addToast: vi.fn(), v3User: { authenticated: true } }),
}));

vi.mock('@/services/api', () => ({
  api: apiMock,
}));

vi.mock('@/services/socket', () => ({
  socketService: socketMock,
}));

vi.mock('@/components/ChatPickerModal', () => ({
  ChatPickerModal: () => null,
}));

vi.mock('@/components/VideoPlayerModal', () => ({
  VideoPlayerModal: () => null,
}));

import { SeriesWatchlistPanel } from '@/components/SeriesWatchlistPanel';

const ruleWithNew: TrackedSeriesRule = {
  id: 1,
  title: 'Severance',
  normalized_title: 'severance',
  enabled: true,
  has_new_episodes: true,
  unseen_count: 2,
  last_season: 2,
  last_episode: 3,
} as TrackedSeriesRule;

const ruleWithoutNew: TrackedSeriesRule = {
  id: 2,
  title: 'Andor',
  normalized_title: 'andor',
  enabled: true,
  has_new_episodes: false,
  unseen_count: 0,
  last_season: 1,
  last_episode: 12,
} as TrackedSeriesRule;

const trackerState: SeriesTrackerStatus = {
  rules: [ruleWithNew, ruleWithoutNew],
  detections: [],
} as unknown as SeriesTrackerStatus;

describe('SeriesWatchlistPanel', () => {
  beforeEach(() => {
    apiMock.getSeriesTrackerState.mockResolvedValue(trackerState);
  });

  it('highlights rows with has_new_episodes, shows count pill, omits always-on green dots and bell icons, and keeps glow after click', async () => {
    render(<SeriesWatchlistPanel />);

    await waitFor(() => {
      expect(screen.getByText(/Tracked Shows \(2\)/)).toBeInTheDocument();
    });

    const severanceRow = screen.getByTitle('Severance');
    const andorRow = screen.getByTitle('Andor');

    // Emerald row highlight + count pill when has_new_episodes is true
    expect(severanceRow.className).toContain('border-emerald-500');
    expect(screen.getAllByLabelText('2 unwatched new episodes').length).toBeGreaterThanOrEqual(2);

    // No always-on green dot on rows without new episodes
    expect(andorRow.className).not.toContain('border-emerald-500');
    expect(andorRow.querySelector('.bg-emerald-500, .bg-emerald-400')).toBeNull();

    // No bell icon on header or watchlist rows
    expect(severanceRow.querySelector('.lucide-bell')).toBeNull();
    expect(andorRow.querySelector('.lucide-bell')).toBeNull();
    const header = screen.getByText(/Tracked Shows \(2\)/).parentElement;
    expect(header?.querySelector('.lucide-bell')).toBeNull();

    // Clicking the row does NOT clear the emerald highlight/glow
    fireEvent.click(severanceRow);
    expect(severanceRow.className).toContain('border-emerald-500');
    expect(screen.getAllByLabelText('2 unwatched new episodes').length).toBeGreaterThanOrEqual(2);
  });
});
