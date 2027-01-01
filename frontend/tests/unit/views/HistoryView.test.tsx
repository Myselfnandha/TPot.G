import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { UploadHistoryItem } from '@/types';
import { HistoryView } from '@/views/HistoryView';

const apiMock = vi.hoisted(() => ({
  getHistory: vi.fn(),
  clearHistory: vi.fn(),
  buildMediaAccessUrl: vi.fn(),
}));

const appMock = vi.hoisted(() => ({
  addToast: vi.fn(),
  v3User: null,
}));

vi.mock('@/services/api', () => ({
  api: apiMock,
}));

vi.mock('@/context/AppContext', () => ({
  useApp: () => appMock,
}));

const sampleHistory: UploadHistoryItem[] = [
  {
    id: 1,
    filename: 'Inception.2010.1080p.mkv',
    file_size: 2_147_483_648,
    chat_id: '-100123456',
    chat_name: 'Media Forum',
    topic_id: 42,
    topic_title: '4K Releases',
    message_id: 501,
    status: 'completed',
    created_at: '2026-12-30T10:00:00Z',
  },
  {
    id: 2,
    filename: 'Sample.Archive.zip',
    file_size: 1024 * 1024,
    chat_id: '-100999',
    chat_name: 'Backup Forum',
    topic_id: 7,
    status: 'failed',
    error_message: 'FloodWait timeout',
    created_at: '2026-12-31T10:00:00Z',
  },
  {
    id: 3,
    filename: 'Notes.pdf',
    file_size: 2048,
    chat_id: 'me',
    chat_name: 'Saved Messages',
    status: 'completed',
    created_at: '2026-12-29T10:00:00Z',
  },
];

describe('HistoryView', () => {
  beforeEach(() => {
    localStorage.clear();
    apiMock.getHistory.mockReset();
    apiMock.clearHistory.mockReset();
    apiMock.buildMediaAccessUrl.mockReset();
    appMock.addToast.mockReset();
    apiMock.getHistory.mockResolvedValue(sampleHistory);
  });

  it('loads transfer history and renders topic badges for items with topic_id/topic_title', async () => {
    render(<HistoryView />);

    await waitFor(() => {
      expect(screen.getByText('3 Records')).toBeInTheDocument();
    });

    const topicBadge = screen.getByTitle('Topic: 4K Releases');
    expect(topicBadge).toBeInTheDocument();
    expect(topicBadge.textContent).toContain('4K Releases');

    // Fallback when topic_id is present without topic_title
    const fallbackBadge = screen.getByTitle('Topic: Topic #7');
    expect(fallbackBadge).toBeInTheDocument();
    expect(fallbackBadge.textContent).toContain('Topic #7');

    // Regular destination renders without a topic badge
    expect(screen.getByText('Saved Messages')).toBeInTheDocument();
  });

  it('renders topic badge in docked mode as well', async () => {
    render(<HistoryView isDocked />);

    await waitFor(() => {
      expect(screen.getByTitle('Topic: 4K Releases')).toBeInTheDocument();
    });
    expect(screen.getByTitle('Topic: Topic #7')).toBeInTheDocument();
  });

  it('filters history by status tab and search query', async () => {
    render(<HistoryView />);

    await waitFor(() => {
      expect(screen.getByText('3 Records')).toBeInTheDocument();
    });

    fireEvent.click(screen.getByRole('button', { name: 'Failed' }));
    expect(screen.getByText(/FloodWait timeout/i)).toBeInTheDocument();
    expect(screen.queryByTitle('Topic: 4K Releases')).not.toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: 'All Transfers' }));
    fireEvent.change(screen.getByPlaceholderText('Search history...'), {
      target: { value: 'Inception' },
    });
    expect(screen.getByTitle('Topic: 4K Releases')).toBeInTheDocument();
    expect(screen.queryByText(/FloodWait timeout/i)).not.toBeInTheDocument();
  });

  it('shows an error banner with retry when loading fails', async () => {
    apiMock.getHistory.mockRejectedValueOnce(new Error('SQLite busy'));

    render(<HistoryView />);

    expect(await screen.findByText('SQLite busy')).toBeInTheDocument();

    apiMock.getHistory.mockResolvedValueOnce([]);
    fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
    expect(await screen.findByText('No transfer records found.')).toBeInTheDocument();
    expect(apiMock.getHistory).toHaveBeenCalledTimes(2);
  });
});
