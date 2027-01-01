import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { ReleasesView } from '@/views/ReleasesView';

const apiMock = vi.hoisted(() => ({
  getStoredToken: vi.fn(() => 'test-token'),
  getReleases: vi.fn(),
  getReleaseWatchlist: vi.fn(),
  refreshReleaseWatchlist: vi.fn(),
  addReleaseWatchlist: vi.fn(),
  removeReleaseWatchlist: vi.fn(),
  getReleaseDetail: vi.fn(),
}));

const appMock = vi.hoisted(() => ({
  addToast: vi.fn(),
  setActiveTab: vi.fn(),
}));

vi.mock('@/services/api', () => ({
  api: apiMock,
  ApiRequestError: class ApiRequestError extends Error {
    status: number;
    constructor(message: string, status = 500) {
      super(message);
      this.status = status;
    }
  },
  toContextualError: (e: unknown, title = 'Error') => ({
    title,
    message: e instanceof Error ? e.message : String(e),
  }),
}));

vi.mock('@/context/AppContext', () => ({
  useApp: () => appMock,
}));

const sampleReleasesResponse = {
  configured: true,
  window: 'this_week',
  type: 'all',
  lang: 'all',
  region: 'IN',
  page: 1,
  total_results: 1,
  total_pages: 1,
  has_more: false,
  items: [
    {
      tmdb_id: 101,
      media_type: 'movie',
      title: 'Dune: Part Two',
      release_date: '2026-12-30',
      original_language: 'en',
      overview: 'Paul Atreides unites with the Fremen.',
      poster_url: null,
      backdrop_url: null,
      providers: [],
      ratings: { tmdb: 8.4 },
    },
  ],
  attribution: {
    tmdb: 'Powered by TMDB',
    justwatch: 'Powered by JustWatch',
  },
};

describe('ReleasesView', () => {
  beforeEach(() => {
    localStorage.clear();
    Object.values(apiMock).forEach((fn) => fn.mockReset());
    appMock.addToast.mockReset();
    appMock.setActiveTab.mockReset();

    apiMock.getReleases.mockResolvedValue(sampleReleasesResponse);
    apiMock.getReleaseWatchlist.mockResolvedValue({
      items: [
        {
          id: 9,
          tmdb_id: 202,
          media_type: 'series',
          title: 'Severance',
          status: 'waiting',
          created_at: '2026-12-01T00:00:00Z',
        },
      ],
    });
  });

  it('loads releases for the default window and renders release cards', async () => {
    render(<ReleasesView />);

    await waitFor(() => {
      expect(apiMock.getReleases).toHaveBeenCalledWith(
        expect.objectContaining({ window: 'this_week', page: 1 }),
      );
      expect(screen.getAllByText('Dune: Part Two').length).toBeGreaterThan(0);
    });
  });

  it('switches to Watchlist mode and displays watchlist items', async () => {
    render(<ReleasesView />);

    await waitFor(() => {
      expect(screen.getAllByText('Dune: Part Two').length).toBeGreaterThan(0);
    });

    fireEvent.click(screen.getByTitle(/Watchlist \(1\)/i));

    await waitFor(() => {
      expect(screen.getAllByText('Severance').length).toBeGreaterThan(0);
    });
  });

  it('renders fallback error banner and retries when fetching releases fails', async () => {
    apiMock.getReleases.mockRejectedValueOnce(new Error('TMDB unreachable'));
    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockResolvedValueOnce(
      new Response(JSON.stringify(sampleReleasesResponse), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      }),
    );

    render(<ReleasesView />);

    expect(await screen.findByText('TMDB unreachable')).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: /Retry/i }));

    await waitFor(() => {
      expect(screen.getAllByText('Dune: Part Two').length).toBeGreaterThan(0);
    });
    expect(fetchSpy).toHaveBeenCalledWith(
      expect.stringContaining('/api/releases?'),
      expect.objectContaining({ method: 'GET' }),
    );
  });
});
