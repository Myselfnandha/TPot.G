import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ChatItem } from '@/types';

const { socketCallbacks, mockSocketService, mockApi } = vi.hoisted(() => {
  const callbacks = new Map<string, (ev: any) => void>();
  return {
    socketCallbacks: callbacks,
    mockSocketService: {
      activeAccountId: 'acc1',
      isConnected: true,
      emitSyncResume: vi.fn(),
      onChatMessageNew: vi.fn((fn: (ev: any) => void) => {
        callbacks.set('chat:message_new', fn);
        return () => callbacks.delete('chat:message_new');
      }),
      onChatMessageEdited: vi.fn((fn: (ev: any) => void) => {
        callbacks.set('chat:message_edited', fn);
        return () => callbacks.delete('chat:message_edited');
      }),
      onChatMessageDeleted: vi.fn((fn: (ev: any) => void) => {
        callbacks.set('chat:message_deleted', fn);
        return () => callbacks.delete('chat:message_deleted');
      }),
      onChatReadUpdated: vi.fn((fn: (ev: any) => void) => {
        callbacks.set('chat:read_updated', fn);
        return () => callbacks.delete('chat:read_updated');
      }),
      onDialogDelta: vi.fn((fn: (ev: any) => void) => {
        callbacks.set('chats:dialog_delta', fn);
        return () => callbacks.delete('chats:dialog_delta');
      }),
      onDialogUpdate: vi.fn((fn: (ev: any) => void) => {
        callbacks.set('chats:dialog_updated', fn);
        return () => callbacks.delete('chats:dialog_updated');
      }),
      onConnectionChange: vi.fn((fn: (ev: any) => void) => {
        callbacks.set('connection', fn);
        return () => callbacks.delete('connection');
      }),
      onNetworkStatus: vi.fn((fn: (ev: any) => void) => {
        callbacks.set('network', fn);
        return () => callbacks.delete('network');
      }),
      onSyncRecovery: vi.fn((fn: (ev: any) => void) => {
        callbacks.set('sync:recovery', fn);
        return () => callbacks.delete('sync:recovery');
      }),
      onSyncRecoveryStarted: vi.fn((fn: (ev: any) => void) => {
        callbacks.set('sync:recovery_started', fn);
        return () => callbacks.delete('sync:recovery_started');
      }),
      onSyncHealthChanged: vi.fn((fn: (ev: any) => void) => {
        callbacks.set('sync:health_changed', fn);
        return () => callbacks.delete('sync:health_changed');
      }),
      onSyncReconcileRequired: vi.fn((fn: (ev: any) => void) => {
        callbacks.set('sync:reconcile_required', fn);
        return () => callbacks.delete('sync:reconcile_required');
      }),
      onSyncAccountChanged: vi.fn((fn: (ev: any) => void) => {
        callbacks.set('sync:account_changed', fn);
        return () => callbacks.delete('sync:account_changed');
      }),
    },
    mockApi: {
      reconcileChat: vi.fn(),
      hydrateChatMessages: vi.fn(),
      onAccountReset: vi.fn(() => () => {}),
    },
  };
});

vi.mock('@/services/socket', () => ({
  socketService: mockSocketService,
}));

vi.mock('@/services/api', () => ({
  api: mockApi,
}));

import { buildScopeKey, chatSyncStore } from '@/services/chatSyncStore';

function makeChat(overrides: Partial<ChatItem> = {}): ChatItem {
  return {
    id: '-100111',
    canonical_peer_id: '-100111',
    account_id: 'acc1',
    title: 'Test Channel',
    type: 'channel',
    unread_count: 2,
    last_message_date: 1000,
    ...overrides,
  } as ChatItem;
}

describe('chatSyncStore', () => {
  beforeEach(() => {
    mockSocketService.isConnected = true;
    mockSocketService.activeAccountId = 'acc1';
    mockApi.reconcileChat.mockReset();
    mockApi.hydrateChatMessages.mockReset();
    chatSyncStore.destroy();
    chatSyncStore.resetForAccountChange('test_init');
  });

  afterEach(() => {
    chatSyncStore.destroy();
  });

  it('builds scope keys and resolves active thread with aliases', () => {
    expect(buildScopeKey('acc1', '-100111')).toBe('acc1::-100111');
    const chat = makeChat({ type: 'saved_messages', id: '123', canonical_peer_id: '123', aliases: ['self'] });
    const scopeKey = chatSyncStore.setActiveThread(chat);
    expect(scopeKey).toBe('acc1::123');
    const thread = chatSyncStore.getThread(scopeKey!, 'acc1', '123');
    expect(thread.aliases.has('me')).toBe(true);
    expect(thread.aliases.has('self')).toBe(true);
  });

  it('applies initial messages, handles optimistic send ack, local edit, and deletion tombstones', () => {
    const chat = makeChat();
    const scopeKey = chatSyncStore.setActiveThread(chat)!;

    chatSyncStore.applyMessagesResponse(scopeKey, {
      chat_id: '-100111',
      canonical_peer_id: '-100111',
      account_id: 'acc1',
      messages: [
        { id: 1, date: '2026-01-01T00:00:00Z', text: 'first', out: false },
        { id: 2, date: '2026-01-01T00:01:00Z', text: 'second', out: false },
      ],
    } as any);

    const nonce = chatSyncStore.addOptimisticMessage(scopeKey, 'sending hello');
    let thread = chatSyncStore.getThread(scopeKey);
    expect(thread.orderedMessages).toHaveLength(3);
    expect(thread.orderedMessages[2].delivery_state).toBe('sending');

    chatSyncStore.confirmOptimisticSend(scopeKey, nonce, {
      message_id: 3,
      message: { id: 3, date: '2026-01-01T00:02:00Z', text: 'sending hello', out: true },
    });
    thread = chatSyncStore.getThread(scopeKey);
    expect(thread.orderedMessages.map((m) => m.id)).toEqual([1, 2, 3]);
    expect(thread.optimisticByNonce.size).toBe(0);

    chatSyncStore.patchMessageTextLocally(scopeKey, 2, 'second edited');
    expect(thread.messagesById.get(2)?.text).toBe('second edited');
    expect(thread.messagesById.get(2)?.edited).toBe(true);

    chatSyncStore.removeMessageLocally(scopeKey, 1);
    expect(thread.deletedIds.has(1)).toBe(true);
    expect(thread.orderedMessages.map((m) => m.id)).toEqual([2, 3]);

    // Deleted tombstone prevents re-insertion of old message
    socketCallbacks.get('chat:message_new')?.({
      account_id: 'acc1',
      canonical_peer_id: '-100111',
      message: { id: 1, date: '2026-01-01T00:00:00Z', text: 'zombie', out: false },
    });
    expect(thread.messagesById.has(1)).toBe(false);
  });

  it('tracks unread counter while scrolled up and processes live WS new/edit/delete events', () => {
    const scopeKey = chatSyncStore.setActiveThread(makeChat())!;
    chatSyncStore.applyMessagesResponse(scopeKey, {
      chat_id: '-100111',
      canonical_peer_id: '-100111',
      account_id: 'acc1',
      messages: [{ id: 10, date: '2026-01-01T00:00:00Z', text: 'base', out: false }],
    } as any);

    chatSyncStore.setScrolledUp(scopeKey, true);
    socketCallbacks.get('chat:message_new')?.({
      account_id: 'acc1',
      canonical_peer_id: '-100111',
      rev: 2,
      message: { id: 11, date: '2026-01-01T00:01:00Z', text: 'live', out: false },
    });
    expect(chatSyncStore.getThread(scopeKey).unreadNewWhileScrolledUp).toBe(1);

    socketCallbacks.get('chat:message_edited')?.({
      account_id: 'acc1',
      canonical_peer_id: '-100111',
      rev: 3,
      message: { id: 11, date: '2026-01-01T00:01:00Z', text: 'live edited', out: false },
    });
    expect(chatSyncStore.getThread(scopeKey).messagesById.get(11)?.text).toBe('live edited');

    socketCallbacks.get('chat:message_deleted')?.({
      account_id: 'acc1',
      canonical_peer_id: '-100111',
      deleted_ids: [11],
    });
    expect(chatSyncStore.getThread(scopeKey).messagesById.has(11)).toBe(false);

    chatSyncStore.clearNewJumpCounter(scopeKey);
    expect(chatSyncStore.getThread(scopeKey).unreadNewWhileScrolledUp).toBe(0);
  });

  it('deduplicates concurrent reconcileThread calls (single-flight)', async () => {
    let resolveReconcile!: (v: any) => void;
    mockApi.reconcileChat.mockReturnValueOnce(new Promise((r) => { resolveReconcile = r; }));

    const scopeKey = chatSyncStore.setActiveThread(makeChat())!;
    const p1 = chatSyncStore.reconcileThread(scopeKey, 'r1');
    const p2 = chatSyncStore.reconcileThread(scopeKey, 'r2');

    expect(mockApi.reconcileChat).toHaveBeenCalledTimes(1);
    resolveReconcile({
      upserts: [{ id: 5, date: '2026-01-01T00:00:00Z', text: 'reconciled', out: false }],
      deleted_ids: [],
    });
    await Promise.all([p1, p2]);
    expect(chatSyncStore.getThread(scopeKey).messagesById.has(5)).toBe(true);
  });

  it('hydrates truncated messages and advances reconciled boundary', async () => {
    mockApi.hydrateChatMessages.mockResolvedValueOnce({
      messages: [{ id: 7, date: '2026-01-01T00:00:00Z', text: 'full text', out: false }],
      deleted_ids: [],
    });

    const scopeKey = chatSyncStore.setActiveThread(makeChat())!;
    chatSyncStore.applyMessagesResponse(scopeKey, {
      chat_id: '-100111',
      canonical_peer_id: '-100111',
      account_id: 'acc1',
      messages: [{ id: 7, date: '2026-01-01T00:00:00Z', text: 'trunc...', text_truncated: true, out: false }],
    } as any);

    await chatSyncStore.hydrateIncomplete(scopeKey, 'test');
    const thread = chatSyncStore.getThread(scopeKey);
    expect(thread.incompleteIds.size).toBe(0);
    expect(thread.messagesById.get(7)?.text).toBe('full text');
    expect(thread.messagesById.get(7)?.text_truncated).toBeUndefined();
    expect(thread.reconciledBoundaryId).toBe(7);
  });

  it('applies dialog deltas, sorts dialogs, and preserves unread zero watermarks', () => {
    chatSyncStore.ensureStarted();
    chatSyncStore.setDialogs([
      makeChat({ id: '-1001', canonical_peer_id: '-1001', last_message_date: 100, unread_count: 3 }),
      makeChat({ id: '-1002', canonical_peer_id: '-1002', last_message_date: 200, unread_count: 5 }),
    ]);
    expect(chatSyncStore.getDialogs().map((d) => d.id)).toEqual(['-1002', '-1001']);

    socketCallbacks.get('chats:dialog_delta')?.({
      account_id: 'acc1',
      canonical_peer_id: '-1001',
      rev: 1,
      delta: { last_message_date: 500, unread_count: 9 },
    });
    expect(chatSyncStore.getDialogs().map((d) => d.id)).toEqual(['-1001', '-1002']);
    expect(chatSyncStore.getDialogs()[0].unread_count).toBe(9);

    chatSyncStore.markDialogUnreadZero('-1001');
    expect(chatSyncStore.getDialogs()[0].unread_count).toBe(0);
  });
});
