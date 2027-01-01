import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import type { ChatItem } from '@/types';
import { ChatForwardModal } from '@/components/chat/ChatForwardModal';

const sampleChats: ChatItem[] = [
  { id: -1001, name: 'Movies Hub', username: 'movieshub', type: 'channel' },
  { id: -1002, name: 'Friends Group', type: 'supergroup' },
];

describe('ChatForwardModal', () => {
  it('renders dialog, filters chats by name/username, and shows empty state', () => {
    render(
      <ChatForwardModal
        chats={sampleChats}
        sourceChatId={-1001}
        forwarding={false}
        onSelectTarget={vi.fn()}
        onClose={vi.fn()}
      />,
    );

    expect(screen.getByRole('dialog', { name: 'Forward message to chat' })).toBeInTheDocument();
    expect(screen.getByText('(current)')).toBeInTheDocument();
    expect(screen.getByText('Friends Group')).toBeInTheDocument();

    const search = screen.getByPlaceholderText('Search chat to forward...');
    fireEvent.change(search, { target: { value: 'movieshub' } });
    expect(screen.getByText('Movies Hub')).toBeInTheDocument();
    expect(screen.queryByText('Friends Group')).not.toBeInTheDocument();

    fireEvent.change(search, { target: { value: 'nonexistent' } });
    expect(screen.getByText('No matching chats.')).toBeInTheDocument();
  });

  it('forwards to Saved Messages or a selected chat and closes on cancel', () => {
    const onSelectTarget = vi.fn();
    const onClose = vi.fn();

    render(
      <ChatForwardModal
        chats={sampleChats}
        sourceChatId={-1001}
        forwarding={false}
        onSelectTarget={onSelectTarget}
        onClose={onClose}
      />,
    );

    fireEvent.click(screen.getByRole('button', { name: /Saved Messages/i }));
    expect(onSelectTarget).toHaveBeenCalledWith('me', 'Saved Messages');

    fireEvent.click(screen.getByRole('button', { name: /Friends Group/i }));
    expect(onSelectTarget).toHaveBeenCalledWith(-1002, 'Friends Group');

    fireEvent.click(screen.getByRole('button', { name: 'Cancel forward' }));
    expect(onClose).toHaveBeenCalledTimes(1);
  });

  it('disables buttons while forwarding', () => {
    render(
      <ChatForwardModal
        chats={sampleChats}
        sourceChatId={-1001}
        forwarding
        onSelectTarget={vi.fn()}
        onClose={vi.fn()}
      />,
    );

    expect(screen.getByRole('button', { name: 'Cancel forward' })).toBeDisabled();
    expect(screen.getByRole('button', { name: /Saved Messages/i })).toBeDisabled();
    expect(screen.getByRole('button', { name: /Friends Group/i })).toBeDisabled();
  });
});
