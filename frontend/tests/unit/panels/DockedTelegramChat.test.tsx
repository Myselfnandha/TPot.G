import { render, screen, waitFor } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { ChatItem, ChatMessage } from '@/types';

const sampleChat: ChatItem = {
  id: -10055,
  name: 'Dev Updates',
  type: 'channel',
  is_forum: false,
  unread_count: 0,
};

const threadState = vi.hoisted(() => ({
  orderedMessages: [] as ChatMessage[],
  initialLoaded: true,
  hasMoreOlder: false,
  loadingMore: false,
  error: null as string | null,
  newJumpCounter: 0,
  isScrolledUp: false,
  lastSyncedAt: null as number | null,
  pendingNonces: [] as string[],
}));

const apiMock = vi.hoisted(() => ({
  getChatMessages: vi.fn(),
  getChatInfo: vi.fn().mockResolvedValue({ id: -10055, title: 'Dev Updates' }),
  markChatRead: vi.fn().mockResolvedValue({}),
  sendChatMessage: vi.fn().mockResolvedValue({}),
}));

const socketMock = vi.hoisted(() => ({
  on: vi.fn(() => () => {}),
  off: vi.fn(),
  emit: vi.fn(),
  isConnected: vi.fn(() => true),
}));

const syncMock = vi.hoisted(() => ({
  resolveScopeForChat: vi.fn(() => ({ scopeKey: 'chat:-10055', chatId: '-10055', topicId: null })),
  getSyncHealth: vi.fn(() => ({ state: 'ok', lastError: null })),
  getThread: vi.fn(() => threadState),
  reconcileThread: vi.fn().mockResolvedValue(undefined),
  applyMessagesResponse: vi.fn(),
  clearNewJumpCounter: vi.fn(),
  setActiveThread: vi.fn(),
  setScrolledUp: vi.fn(),
  markDialogUnreadZero: vi.fn(),
  addOptimisticMessage: vi.fn(() => 'nonce-1'),
  confirmOptimisticSend: vi.fn(),
  markOptimisticFailed: vi.fn(),
  patchMessageObject: vi.fn(),
  patchMessageTextLocally: vi.fn(),
  removeMessageLocally: vi.fn(),
}));

vi.mock('@/context/AppContext', () => ({
  useApp: () => ({ addToast: vi.fn(), v3User: { authenticated: true } }),
}));

vi.mock('@/services/api', () => ({
  api: apiMock,
  toContextualError: (err: unknown) => ({ title: 'Error', message: String(err) }),
}));

vi.mock('@/services/socket', () => ({
  socketService: socketMock,
}));

vi.mock('@/services/chatSyncStore', () => ({
  chatSyncStore: syncMock,
  useSyncStoreVersion: () => 0,
  useThreadSyncState: () => threadState,
}));

vi.mock('@/components/chat/ChatRichMedia', () => ({
  ChatRichMedia: () => null,
}));
vi.mock('@/components/chat/ChatForwardModal', () => ({
  ChatForwardModal: () => null,
}));
vi.mock('@/components/chat/ChatInfoDrawer', () => ({
  ChatInfoDrawer: () => null,
}));

import { DockedTelegramChat } from '@/components/DockedTelegramChat';

describe('DockedTelegramChat', () => {
  beforeEach(() => {
    threadState.orderedMessages = [];
    threadState.initialLoaded = true;
    threadState.hasMoreOlder = false;
    threadState.loadingMore = false;
    threadState.error = null;
    apiMock.getChatMessages.mockResolvedValue({ messages: [], has_more: false });
    if (!Element.prototype.scrollTo) {
      Element.prototype.scrollTo = vi.fn();
    }
  });

  it('renders chat header and empty state when there are no messages', async () => {
    render(
      <DockedTelegramChat
        chat={sampleChat}
        onBackToChats={vi.fn()}
      />,
    );

    expect(screen.getByText('Dev Updates')).toBeInTheDocument();
    await waitFor(() => {
      expect(syncMock.setActiveThread).toHaveBeenCalled();
    });
    expect(screen.getByText(/No recent messages in this chat/i)).toBeInTheDocument();
  });

  it('renders messages when thread contains items', () => {
    threadState.orderedMessages = [
      {
        id: 101,
        text: 'Hello from Telegram test',
        date: '2026-01-01T12:00:00Z',
        sender_name: 'Alice',
        out: false,
      } as ChatMessage,
    ];

    render(
      <DockedTelegramChat
        chat={sampleChat}
        onBackToChats={vi.fn()}
      />,
    );

    expect(screen.getByText('Hello from Telegram test')).toBeInTheDocument();
  });
});
