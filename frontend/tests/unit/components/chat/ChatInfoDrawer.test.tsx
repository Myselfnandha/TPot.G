import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import type { ChatInfo, ChatItem } from '@/types';
import { ChatInfoDrawer } from '@/components/chat/ChatInfoDrawer';

vi.mock('@/components/chat/RichMessageText', () => ({
  RichMessageText: ({ text }: { text: string }) => <span>{text}</span>,
}));

const channelChat: ChatItem = {
  id: -1001,
  name: 'Tech News',
  username: 'technews',
  type: 'channel',
};

const sampleInfo: ChatInfo = {
  id: -1001,
  name: 'Tech News Official',
  username: 'technews',
  type: 'channel',
  participants_count: 1250,
  verified: true,
  scam: true,
  slowmode_seconds: 10,
  about: 'Daily updates about software',
  left: false,
};

describe('ChatInfoDrawer', () => {
  it('renders chat info metadata, badges, and triggers mark read, leave, filter, and close', () => {
    const onSelectMediaFilter = vi.fn();
    const onMarkRead = vi.fn();
    const onJoinOrLeave = vi.fn();
    const onClose = vi.fn();

    render(
      <ChatInfoDrawer
        chat={channelChat}
        chatInfo={sampleInfo}
        loadingInfo={false}
        mediaFilter="video"
        joiningOrLeaving={false}
        onSelectMediaFilter={onSelectMediaFilter}
        onMarkRead={onMarkRead}
        onJoinOrLeave={onJoinOrLeave}
        onClose={onClose}
      />,
    );

    expect(screen.getByText('Tech News Official')).toBeInTheDocument();
    expect(screen.getByText('SCAM')).toBeInTheDocument();
    expect(screen.getByText('@technews')).toBeInTheDocument();
    expect(screen.getByText('1,250')).toBeInTheDocument();
    expect(screen.getByText('Slowmode 10s')).toBeInTheDocument();
    expect(screen.getByText('Daily updates about software')).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: 'Mark Read' }));
    expect(onMarkRead).toHaveBeenCalledTimes(1);

    fireEvent.click(screen.getByRole('button', { name: 'Leave' }));
    expect(onJoinOrLeave).toHaveBeenCalledWith(false);

    fireEvent.click(screen.getByRole('button', { name: 'Photos' }));
    expect(onSelectMediaFilter).toHaveBeenCalledWith('photo');

    fireEvent.click(screen.getByRole('button', { name: 'Close chat info' }));
    expect(onClose).toHaveBeenCalledTimes(1);
  });

  it('shows Join button when left is true and hides Join/Leave for private chats', () => {
    const onJoinOrLeave = vi.fn();
    const { rerender } = render(
      <ChatInfoDrawer
        chat={channelChat}
        chatInfo={{ ...sampleInfo, left: true }}
        loadingInfo={false}
        mediaFilter="all"
        joiningOrLeaving={false}
        onSelectMediaFilter={vi.fn()}
        onMarkRead={vi.fn()}
        onJoinOrLeave={onJoinOrLeave}
        onClose={vi.fn()}
      />,
    );

    fireEvent.click(screen.getByRole('button', { name: 'Join' }));
    expect(onJoinOrLeave).toHaveBeenCalledWith(true);

    rerender(
      <ChatInfoDrawer
        chat={{ id: 55, name: 'Alice', type: 'contact' }}
        chatInfo={null}
        loadingInfo
        mediaFilter="all"
        joiningOrLeaving={false}
        onSelectMediaFilter={vi.fn()}
        onMarkRead={vi.fn()}
        onJoinOrLeave={onJoinOrLeave}
        onClose={vi.fn()}
      />,
    );

    expect(screen.queryByRole('button', { name: 'Join' })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Leave' })).not.toBeInTheDocument();
  });
});
