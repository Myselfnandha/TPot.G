import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { ChatItem } from '@/types';

const sampleChats: ChatItem[] = [
  { id: -1001, name: 'Movies Hub', type: 'channel', is_forum: false, unread_count: 2 },
  { id: -1002, name: 'Series Forum', type: 'supergroup', is_forum: true, unread_count: 0 },
];

const apiMock = vi.hoisted(() => ({
  getChats: vi.fn(),
  getChatTopics: vi.fn(),
  resolveChat: vi.fn(),
}));

const syncMock = vi.hoisted(() => ({
  dialogs: [] as ChatItem[],
  ensureStarted: vi.fn(),
  getDialogs: vi.fn(() => syncMock.dialogs),
  setDialogs: vi.fn((next: ChatItem[]) => {
    syncMock.dialogs = next;
  }),
  markDialogUnreadZero: vi.fn(),
  markChatRead: vi.fn(),
}));

vi.mock('@/context/AppContext', () => ({
  useApp: () => ({ addToast: vi.fn() }),
}));

vi.mock('@/services/api', () => ({
  api: apiMock,
}));

vi.mock('@/services/chatSyncStore', () => ({
  chatSyncStore: syncMock,
  useSyncedDialogs: () => ({ dialogs: syncMock.dialogs }),
}));

vi.mock('@/lib/useMediaQuery', () => ({
  useMediaQuery: () => true,
}));

vi.mock('@/components/DockedTelegramChat', () => ({
  DockedTelegramChat: ({ chat, topicTitle }: { chat: ChatItem; topicTitle?: string }) => (
    <div data-testid="mock-telegram-chat">
      <span>{chat.name}</span>
      {topicTitle && <span>{topicTitle}</span>}
    </div>
  ),
}));

import { DockedChannelPicker } from '@/components/DockedChannelPicker';

describe('DockedChannelPicker', () => {
  beforeEach(() => {
    localStorage.clear();
    syncMock.dialogs = [];
    apiMock.getChats.mockResolvedValue(sampleChats);
    apiMock.getChatTopics.mockResolvedValue([
      { id: 10, title: 'General Topic', unread_count: 0 },
      { id: 20, title: 'Releases Topic', unread_count: 3 },
    ]);
  });

  it('renders chat list and filters via search input', async () => {
    render(<DockedChannelPicker onSelect={vi.fn()} />);

    expect(await screen.findByText('Movies Hub')).toBeInTheDocument();
    expect(screen.getByText('Series Forum')).toBeInTheDocument();

    const searchInput = screen.getByLabelText('Search chats and channels');
    fireEvent.change(searchInput, { target: { value: 'Movies' } });

    expect(screen.getByText('Movies Hub')).toBeInTheDocument();
    expect(screen.queryByText('Series Forum')).not.toBeInTheDocument();
  });

  it('expands forum topics when clicking a forum chat', async () => {
    render(<DockedChannelPicker onSelect={vi.fn()} onSelectTopic={vi.fn()} />);

    const forumBtn = await screen.findByText('Series Forum');
    fireEvent.click(forumBtn);

    await waitFor(() => {
      expect(apiMock.getChatTopics).toHaveBeenCalledWith(-1002);
    });
    expect(await screen.findByText('Releases Topic')).toBeInTheDocument();
  });

  it('calls onSelect and auto-expands dock width when clicking a regular chat', async () => {
    const onSelect = vi.fn();
    render(<DockedChannelPicker onSelect={onSelect} />);

    const chatBtn = await screen.findByText('Movies Hub');
    fireEvent.click(chatBtn);

    expect(onSelect).toHaveBeenCalledWith(expect.objectContaining({ id: -1001 }));
    await waitFor(() => {
      expect(screen.getByTestId('mock-telegram-chat')).toBeInTheDocument();
      const separator = screen.getByRole('separator', { name: 'Resize Telegram chat dock' });
      expect(Number(separator.getAttribute('aria-valuemin'))).toBeGreaterThanOrEqual(460);
    });
  });
});
