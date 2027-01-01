import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { ChatItem, ForumTopicItem } from '@/types';
import { ChatPickerModal } from '@/components/ChatPickerModal';

const apiMock = vi.hoisted(() => ({
  getChats: vi.fn(),
  getChatTopics: vi.fn(),
}));

vi.mock('@/services/api', () => ({
  api: apiMock,
}));

const sampleChats: ChatItem[] = [
  { id: 'me', name: 'Saved Messages', type: 'saved_messages' },
  { id: -1001, name: 'Movies Channel', username: 'movies_ch', type: 'channel' },
  {
    id: -1002,
    name: 'Media Forum',
    type: 'supergroup',
    is_forum: true,
    unread_count: 5,
  },
  { id: 42, name: 'Helper Bot', username: 'helper_bot', type: 'bot' },
  { id: 99, name: 'Alice Contact', type: 'contact', is_contact: true },
];

const sampleTopics: ForumTopicItem[] = [
  { id: 1, title: 'General' },
  { id: 2, title: '4K Releases', is_closed: false },
  { id: 3, title: 'Archived Topic', closed: true },
];

describe('ChatPickerModal', () => {
  beforeEach(() => {
    apiMock.getChats.mockReset();
    apiMock.getChatTopics.mockReset();
    apiMock.getChats.mockResolvedValue(sampleChats);
    apiMock.getChatTopics.mockResolvedValue(sampleTopics);
  });

  it('loads chats on open, hides contacts in All without search, and filters by tab and search', async () => {
    render(
      <ChatPickerModal
        open
        onOpenChange={vi.fn()}
        onSelect={vi.fn()}
      />,
    );

    await waitFor(() => {
      expect(screen.getByText('Movies Channel')).toBeInTheDocument();
    });
    expect(apiMock.getChats).toHaveBeenCalledWith(false);
    expect(screen.queryByText('Alice Contact')).not.toBeInTheDocument();

    // Filter by Contacts tab shows contact
    const contactsTab = screen.getByRole('button', { name: 'Contacts' });
    fireEvent.click(contactsTab);
    expect(contactsTab).toHaveAttribute('aria-pressed', 'true');
    expect(screen.getByText('Alice Contact')).toBeInTheDocument();
    expect(screen.queryByText('Movies Channel')).not.toBeInTheDocument();

    // Back to All + search reveals contact
    fireEvent.click(screen.getByRole('button', { name: 'All' }));
    fireEvent.change(screen.getByPlaceholderText(/Search chats/i), {
      target: { value: 'alice' },
    });
    expect(screen.getByText('Alice Contact')).toBeInTheDocument();
  });

  it('selects a regular chat and closes modal', async () => {
    const onSelect = vi.fn();
    const onOpenChange = vi.fn();

    render(
      <ChatPickerModal
        open
        onOpenChange={onOpenChange}
        onSelect={onSelect}
        selectedChatId={-1001}
      />,
    );

    const movieBtn = await screen.findByText('Movies Channel');
    fireEvent.click(movieBtn);

    expect(onSelect).toHaveBeenCalledWith(sampleChats[1]);
    expect(onOpenChange).toHaveBeenCalledWith(false);
  });

  it('selects forum chat directly when requireTopicForForum is false', async () => {
    const onSelect = vi.fn();
    const onOpenChange = vi.fn();

    render(
      <ChatPickerModal
        open
        onOpenChange={onOpenChange}
        onSelect={onSelect}
        requireTopicForForum={false}
      />,
    );

    const forumBtn = await screen.findByText('Media Forum');
    fireEvent.click(forumBtn);

    expect(apiMock.getChatTopics).not.toHaveBeenCalled();
    expect(onSelect).toHaveBeenCalledWith(sampleChats[2]);
    expect(onOpenChange).toHaveBeenCalledWith(false);
  });

  it('expands forum topics, selects open topic, and disables closed topics when requireTopicForForum is true', async () => {
    const onSelect = vi.fn();
    const onSelectTopic = vi.fn();
    const onOpenChange = vi.fn();

    render(
      <ChatPickerModal
        open
        onOpenChange={onOpenChange}
        onSelect={onSelect}
        onSelectTopic={onSelectTopic}
        requireTopicForForum
        selectedChatId={-1002}
        selectedTopicId={2}
      />,
    );

    const forumBtn = await screen.findByText('Media Forum');
    expect(screen.getByText('Forum Supergroup • Pick a topic')).toBeInTheDocument();

    fireEvent.click(forumBtn);
    expect(onSelect).not.toHaveBeenCalled();

    await waitFor(() => {
      expect(apiMock.getChatTopics).toHaveBeenCalledWith(-1002);
      expect(screen.getByText('4K Releases')).toBeInTheDocument();
    });

    // Closed topic is disabled and shows Closed badge
    const closedBtn = screen.getByRole('button', { name: /Archived Topic/i });
    expect(closedBtn).toBeDisabled();
    expect(screen.getByText('Closed')).toBeInTheDocument();
    fireEvent.click(closedBtn);
    expect(onSelectTopic).not.toHaveBeenCalled();

    // Clicking open topic invokes onSelectTopic and closes modal
    fireEvent.click(screen.getByRole('button', { name: /4K Releases/i }));
    expect(onSelectTopic).toHaveBeenCalledWith(sampleChats[2], sampleTopics[1]);
    expect(onOpenChange).toHaveBeenCalledWith(false);
  });

  it('shows topic load error and retries fetching topics', async () => {
    apiMock.getChatTopics
      .mockRejectedValueOnce(new Error('Topics unavailable'))
      .mockResolvedValueOnce(sampleTopics);

    render(
      <ChatPickerModal
        open
        onOpenChange={vi.fn()}
        onSelect={vi.fn()}
        requireTopicForForum
      />,
    );

    fireEvent.click(await screen.findByText('Media Forum'));
    expect(await screen.findByText('Topics unavailable')).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
    expect(await screen.findByText('General')).toBeInTheDocument();
    expect(apiMock.getChatTopics).toHaveBeenCalledTimes(2);
  });

  it('handles refresh and chat load error', async () => {
    apiMock.getChats.mockRejectedValueOnce(new Error('Dialogs failed'));

    render(
      <ChatPickerModal
        open
        onOpenChange={vi.fn()}
        onSelect={vi.fn()}
      />,
    );

    expect(await screen.findByText('Dialogs failed')).toBeInTheDocument();

    apiMock.getChats.mockResolvedValueOnce(sampleChats);
    fireEvent.click(screen.getByRole('button', { name: 'Refresh chats list' }));
    expect(await screen.findByText('Movies Channel')).toBeInTheDocument();
    expect(apiMock.getChats).toHaveBeenCalledWith(true);
  });
});
