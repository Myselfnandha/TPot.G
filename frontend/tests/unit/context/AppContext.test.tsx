import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { AppProvider, useApp } from '@/context/AppContext';

const apiMock = vi.hoisted(() => ({
  getAuthStatus: vi.fn(),
  getDeviceAuthStatus: vi.fn(),
  getTasks: vi.fn(),
}));

const socketMock = vi.hoisted(() => ({
  init: vi.fn(),
  onConnectionChange: vi.fn(() => vi.fn()),
  onFloodWait: vi.fn(() => vi.fn()),
  onQueueSnapshot: vi.fn(() => vi.fn()),
  onUploadProgress: vi.fn(() => vi.fn()),
  onSeriesEpisode: vi.fn(() => vi.fn()),
  refreshConnection: vi.fn(),
}));

vi.mock('@/services/api', () => ({
  api: apiMock,
  ApiRequestError: class ApiRequestError extends Error {
    status: number;
    constructor(message: string, status: number) {
      super(message);
      this.status = status;
    }
  },
  toContextualError: (_err: unknown, title: string, fallback: string) => ({
    title,
    message: fallback,
  }),
}));

vi.mock('@/services/socket', () => ({
  socketService: socketMock,
}));

function TestConsumer() {
  const {
    uploadQueue,
    activeUploadsCount,
    selectedChat,
    setSelectedChat,
    toasts,
    addToast,
    removeToast,
  } = useApp();

  return (
    <div>
      <div data-testid="queue">{JSON.stringify(uploadQueue)}</div>
      <div data-testid="active-count">{activeUploadsCount}</div>
      <div data-testid="selected-chat">{JSON.stringify(selectedChat)}</div>
      <div data-testid="toasts">{JSON.stringify(toasts)}</div>

      <button
        type="button"
        onClick={() =>
          setSelectedChat({ id: -1009, name: 'Test Channel', type: 'channel' })
        }
      >
        Switch Chat
      </button>
      <button
        type="button"
        onClick={() =>
          addToast({ type: 'info', title: 'Notice', message: 'Hello world' })
        }
      >
        Add Toast
      </button>
      <button
        type="button"
        onClick={() => {
          if (toasts[0]) removeToast(toasts[0].id);
        }}
      >
        Dismiss First Toast
      </button>
    </div>
  );
}

describe('AppContext', () => {
  beforeEach(() => {
    localStorage.clear();
    apiMock.getAuthStatus.mockReset();
    apiMock.getDeviceAuthStatus.mockReset();
    apiMock.getTasks.mockReset();
    apiMock.getAuthStatus.mockResolvedValue({ authenticated: false });
    apiMock.getDeviceAuthStatus.mockResolvedValue({ authenticated: false });
    apiMock.getTasks.mockResolvedValue([]);
  });

  it('marks un-transferred persisted queued upload items as paused on reload', async () => {
    localStorage.setItem(
      'tg_upload_queue',
      JSON.stringify([
        {
          id: 'local-1',
          filename: 'local.mkv',
          fileSize: 1000,
          chatId: 'me',
          chatName: 'Saved Messages',
          status: 'queued',
          progress: 0,
          uploadedBytes: 0,
          speed: 500,
          eta: 10,
          currentPart: 1,
          totalParts: 1,
          transferredToServer: false,
        },
        {
          id: 'server-1',
          filename: 'server.mkv',
          fileSize: 2000,
          chatId: 'me',
          chatName: 'Saved Messages',
          status: 'queued',
          progress: 25,
          uploadedBytes: 500,
          speed: 500,
          eta: 3,
          currentPart: 1,
          totalParts: 1,
          transferredToServer: true,
        },
      ]),
    );

    render(
      <AppProvider>
        <TestConsumer />
      </AppProvider>,
    );

    const queue = JSON.parse(screen.getByTestId('queue').textContent || '[]');
    const localItem = queue.find((t: any) => t.id === 'local-1');
    const serverItem = queue.find((t: any) => t.id === 'server-1');

    expect(localItem.status).toBe('paused');
    expect(localItem.isTransferring).toBe(false);
    expect(localItem.speed).toBe(0);
    expect(localItem.eta).toBe(0);
    expect(localItem.statusReason).toMatch(/Page reloaded before transfer/i);

    expect(serverItem.status).toBe('queued');
    expect(serverItem.speed).toBe(0);
    expect(screen.getByTestId('active-count').textContent).toBe('1');

    await waitFor(() => {
      expect(apiMock.getAuthStatus).toHaveBeenCalled();
    });
  });

  it('persists selectedChat to localStorage and restores it on reload', async () => {
    const { unmount } = render(
      <AppProvider>
        <TestConsumer />
      </AppProvider>,
    );

    const initialChat = JSON.parse(screen.getByTestId('selected-chat').textContent || '{}');
    expect(initialChat.id).toBe('me');

    fireEvent.click(screen.getByRole('button', { name: 'Switch Chat' }));
    const saved = JSON.parse(localStorage.getItem('tg_selected_chat') || '{}');
    expect(saved).toEqual({ id: -1009, name: 'Test Channel', type: 'channel' });

    unmount();

    render(
      <AppProvider>
        <TestConsumer />
      </AppProvider>,
    );
    const restoredChat = JSON.parse(screen.getByTestId('selected-chat').textContent || '{}');
    expect(restoredChat).toEqual({ id: -1009, name: 'Test Channel', type: 'channel' });

    await waitFor(() => {
      expect(apiMock.getAuthStatus).toHaveBeenCalled();
    });
  });

  it('adds, deduplicates, and dismisses toasts', async () => {
    render(
      <AppProvider>
        <TestConsumer />
      </AppProvider>,
    );

    act(() => {
      fireEvent.click(screen.getByRole('button', { name: 'Add Toast' }));
    });
    let toasts = JSON.parse(screen.getByTestId('toasts').textContent || '[]');
    expect(toasts).toHaveLength(1);
    expect(toasts[0]).toMatchObject({ type: 'info', title: 'Notice', message: 'Hello world', count: 1 });

    // Adding identical toast within 2.5s increments count
    act(() => {
      fireEvent.click(screen.getByRole('button', { name: 'Add Toast' }));
    });
    toasts = JSON.parse(screen.getByTestId('toasts').textContent || '[]');
    expect(toasts).toHaveLength(1);
    expect(toasts[0].count).toBe(2);
    expect(toasts[0].message).toBe('Hello world (2x)');

    // Dismiss removes toast
    act(() => {
      fireEvent.click(screen.getByRole('button', { name: 'Dismiss First Toast' }));
    });
    toasts = JSON.parse(screen.getByTestId('toasts').textContent || '[]');
    expect(toasts).toHaveLength(0);

    await waitFor(() => {
      expect(apiMock.getAuthStatus).toHaveBeenCalled();
    });
  });
});
