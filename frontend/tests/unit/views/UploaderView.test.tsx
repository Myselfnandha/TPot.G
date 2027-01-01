import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import type { Dispatch, SetStateAction } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ChatItem, ForumTopicItem, UploadTask } from '@/types';
import { UploaderView } from '@/views/UploaderView';

const apiMock = vi.hoisted(() => ({
  getStoredToken: vi.fn(() => 'test-token'),
  getChunkUploadStatus: vi.fn(),
  completeChunkUpload: vi.fn(),
  pauseTask: vi.fn().mockResolvedValue({}),
  resumeTask: vi.fn().mockResolvedValue({}),
  cancelTask: vi.fn().mockResolvedValue({}),
  deleteTask: vi.fn().mockResolvedValue({}),
  retryTask: vi.fn().mockResolvedValue({}),
  clearCompletedUploads: vi.fn().mockResolvedValue({}),
  cancelAllUploads: vi.fn().mockResolvedValue({}),
  retryFailedUploads: vi.fn().mockResolvedValue({}),
  pauseAllUploads: vi.fn().mockResolvedValue({}),
  resumeAllUploads: vi.fn().mockResolvedValue({}),
  getTasks: vi.fn().mockResolvedValue([]),
  getConcurrency: vi.fn().mockResolvedValue({ max_concurrent: 1 }),
  setConcurrency: vi.fn().mockResolvedValue({}),
  setSpeedLimit: vi.fn().mockResolvedValue({}),
}));

const appState = vi.hoisted(() => ({
  selectedChat: {
    id: -100222,
    name: 'Media Forum',
    type: 'supergroup',
    is_forum: true,
  } as ChatItem,
  uploadQueue: [] as UploadTask[],
  addToast: vi.fn(),
  authStatus: { authenticated: true, user: { name: 'Tester', username: 'tester', is_premium: false } },
  v3User: null,
}));

const setSelectedChatMock = vi.fn((chat: ChatItem) => {
  appState.selectedChat = chat;
});

const setUploadQueueMock: Dispatch<SetStateAction<UploadTask[]>> = vi.fn((updater) => {
  appState.uploadQueue =
    typeof updater === 'function' ? updater(appState.uploadQueue) : updater;
});

vi.mock('@/services/api', () => ({
  api: apiMock,
}));

vi.mock('@/context/AppContext', () => ({
  useApp: () => ({
    selectedChat: appState.selectedChat,
    setSelectedChat: setSelectedChatMock,
    uploadQueue: appState.uploadQueue,
    setUploadQueue: setUploadQueueMock,
    addToast: appState.addToast,
    authStatus: appState.authStatus,
    v3User: appState.v3User,
  }),
}));

const forumChat: ChatItem = {
  id: -100222,
  name: 'Media Forum',
  type: 'supergroup',
  is_forum: true,
};

const forumTopic: ForumTopicItem = {
  id: 77,
  title: '4K Releases',
};

vi.mock('@/components/ChatPickerModal', () => ({
  ChatPickerModal: ({
    open,
    onSelectTopic,
    onOpenChange,
  }: {
    open: boolean;
    onSelectTopic?: (chat: ChatItem, topic: ForumTopicItem) => void;
    onOpenChange: (open: boolean) => void;
  }) =>
    open ? (
      <div data-testid="mock-chat-picker">
        <button
          type="button"
          onClick={() => {
            onSelectTopic?.(forumChat, forumTopic);
            onOpenChange(false);
          }}
        >
          Pick 4K Releases Topic
        </button>
      </div>
    ) : null,
}));

class MockXMLHttpRequest {
  static instances: MockXMLHttpRequest[] = [];
  withCredentials = false;
  status = 200;
  method = '';
  url = '';
  body: FormData | null = null;
  upload = { onprogress: null as ((e: ProgressEvent) => void) | null };
  onload: (() => void) | null = null;
  onerror: (() => void) | null = null;
  onabort: (() => void) | null = null;
  setRequestHeader = vi.fn();

  constructor() {
    MockXMLHttpRequest.instances.push(this);
  }

  open(method: string, url: string) {
    this.method = method;
    this.url = url;
  }

  send(body: FormData) {
    this.body = body;
  }

  abort() {
    this.onabort?.();
  }
}

describe('UploaderView', () => {
  const OriginalXHR = globalThis.XMLHttpRequest;

  beforeEach(() => {
    localStorage.clear();
    MockXMLHttpRequest.instances = [];
    globalThis.XMLHttpRequest = MockXMLHttpRequest as unknown as typeof XMLHttpRequest;

    appState.selectedChat = { ...forumChat };
    appState.uploadQueue = [];
    appState.addToast.mockReset();
    setSelectedChatMock.mockClear();
    (setUploadQueueMock as ReturnType<typeof vi.fn>).mockClear();
    Object.values(apiMock).forEach((fn) => fn.mockClear());
    apiMock.getConcurrency.mockResolvedValue({ max_concurrent: 1 });
    apiMock.getTasks.mockResolvedValue([]);
    apiMock.resumeTask.mockResolvedValue({});
  });

  afterEach(() => {
    globalThis.XMLHttpRequest = OriginalXHR;
  });

  it('requires selecting a topic for a forum destination before uploading files', async () => {
    const { container } = render(<UploaderView />);

    expect(screen.getByRole('button', { name: /Select topic required/i })).toBeInTheDocument();

    const fileInput = container.querySelector('input[type="file"]:not([webkitdirectory])') as HTMLInputElement;
    const file = new File(['hello'], 'movie.mp4', { type: 'video/mp4' });
    fireEvent.change(fileInput, { target: { files: [file] } });

    await waitFor(() => {
      expect(appState.addToast).toHaveBeenCalledWith(
        expect.objectContaining({
          type: 'warning',
          title: 'Select a Forum Topic',
        }),
      );
      expect(screen.getByTestId('mock-chat-picker')).toBeInTheDocument();
    });
    expect(appState.uploadQueue).toHaveLength(0);
  });

  it('renders # Topic Name badge in Destination bar and Active Upload Queue after picking a forum topic', async () => {
    const { container, rerender } = render(<UploaderView />);

    // Open picker via the warning pill and select the topic
    fireEvent.click(screen.getByRole('button', { name: /Select topic required/i }));
    fireEvent.click(screen.getByRole('button', { name: 'Pick 4K Releases Topic' }));

    await waitFor(() => {
      expect(screen.getByTitle('Topic: 4K Releases')).toBeInTheDocument();
    });
    expect(screen.getByTitle('Topic: 4K Releases').textContent).toContain('4K Releases');

    // Add a file now that a topic is selected
    const fileInput = container.querySelector('input[type="file"]:not([webkitdirectory])') as HTMLInputElement;
    const file = new File(['video-bytes'], 'episode.mp4', { type: 'video/mp4' });
    fireEvent.change(fileInput, { target: { files: [file] } });

    await waitFor(() => {
      expect(appState.uploadQueue).toHaveLength(1);
    });
    expect(appState.uploadQueue[0].topicId).toBe(77);
    expect(appState.uploadQueue[0].topicTitle).toBe('4K Releases');

    // Rerender with the updated mock context queue to verify queue badge rendering
    rerender(<UploaderView />);

    const topicBadges = screen.getAllByTitle('Topic: 4K Releases');
    expect(topicBadges.length).toBeGreaterThanOrEqual(2);
    expect(topicBadges[1].textContent).toContain('4K Releases');
  });

  it('auto-advances the next queued local file when a server-side upload completes', async () => {
    const secondFile = new File(['second-file-content'], 'part2.mp4', { type: 'video/mp4' });

    appState.uploadQueue = [
      {
        id: 'task-server-1',
        filename: 'part1.mp4',
        fileSize: 1024,
        chatId: -100222,
        chatName: 'Media Forum',
        topicId: 77,
        topicTitle: '4K Releases',
        category: 'video',
        status: 'uploading',
        progress: 50,
        uploadedBytes: 512,
        speed: 100,
        eta: 5,
        currentPart: 1,
        totalParts: 1,
        transferredToServer: true,
        isTransferring: false,
      },
      {
        id: 'task-local-2',
        file: secondFile,
        filename: 'part2.mp4',
        fileSize: secondFile.size,
        chatId: -100222,
        chatName: 'Media Forum',
        topicId: 77,
        topicTitle: '4K Releases',
        category: 'video',
        status: 'queued',
        progress: 0,
        uploadedBytes: 0,
        speed: 0,
        eta: 0,
        currentPart: 1,
        totalParts: 1,
        transferredToServer: false,
        isTransferring: false,
      },
    ];

    const { rerender } = render(<UploaderView />);

    // Wait past the 50ms scheduler tick: concurrency is 1, so task-local-2 MUST wait
    await act(async () => {
      await new Promise((r) => setTimeout(r, 90));
    });
    expect(MockXMLHttpRequest.instances).toHaveLength(0);

    // Server-side upload completes -> slot opens up
    appState.uploadQueue = [
      { ...appState.uploadQueue[0], status: 'completed', progress: 100, uploadedBytes: 1024 },
      { ...appState.uploadQueue[1] },
    ];
    rerender(<UploaderView />);

    await waitFor(() => {
      expect(MockXMLHttpRequest.instances).toHaveLength(1);
    });
    expect(MockXMLHttpRequest.instances[0].method).toBe('POST');
    expect(MockXMLHttpRequest.instances[0].url).toBe('/api/upload');
    expect(MockXMLHttpRequest.instances[0].body?.get('upload_id')).toBe('task-local-2');
    expect(MockXMLHttpRequest.instances[0].body?.get('topic_id')).toBe('77');
    expect(MockXMLHttpRequest.instances[0].body?.get('topic_title')).toBe('4K Releases');
  });

  it('syncs maxConcurrency from api.getConcurrency() on mount', async () => {
    apiMock.getConcurrency.mockResolvedValue({ max_concurrent: 2 });
    render(<UploaderView />);

    await waitFor(() => {
      expect(apiMock.getConcurrency).toHaveBeenCalledTimes(1);
      expect(screen.getByText('2x')).toBeInTheDocument();
    });
  });

  it('marks vanished server task failed on 404 during resume instead of leaving it stuck queued', async () => {
    apiMock.resumeTask.mockRejectedValue(Object.assign(new Error('Not Found'), { status: 404 }));
    appState.uploadQueue = [
      {
        id: 'ghost-srv-1',
        filename: 'takeout-012.zip',
        fileSize: 2_000_000,
        chatId: -100222,
        chatName: 'Media Forum',
        status: 'paused',
        progress: 0,
        partProgress: 50,
        uploadedBytes: 0,
        speed: 0,
        eta: 0,
        currentPart: 1,
        totalParts: 2,
        transferredToServer: true,
        isTransferring: false,
      },
    ];

    render(<UploaderView />);
    fireEvent.click(screen.getByRole('button', { name: 'Resume takeout-012.zip' }));

    await waitFor(() => {
      expect(apiMock.resumeTask).toHaveBeenCalledWith('ghost-srv-1');
      expect(appState.uploadQueue[0].status).toBe('failed');
      expect(appState.uploadQueue[0].partProgress).toBe(0);
      expect(appState.uploadQueue[0].error).toMatch(/Server task lost after restart/i);
    });
  });

  it('allows re-adding an orphaned file without File handle and replaces the orphaned row', async () => {
    localStorage.setItem(
      'tg_upload_options',
      JSON.stringify({
        topic: { chat_id: '-100222', topic_id: 77, topic_title: '4K Releases' },
      }),
    );
    const readded = new File(['abc123'], 'orphan.mp4', { type: 'video/mp4' });
    appState.uploadQueue = [
      {
        id: 'orphan-old',
        filename: 'orphan.mp4',
        fileSize: readded.size,
        chatId: -100222,
        chatName: 'Media Forum',
        topicId: 77,
        topicTitle: '4K Releases',
        status: 'paused',
        progress: 0,
        uploadedBytes: 0,
        speed: 0,
        eta: 0,
        currentPart: 1,
        totalParts: 1,
        transferredToServer: false,
        isTransferring: false,
      },
    ];

    const { container } = render(<UploaderView />);
    const fileInput = container.querySelector('input[type="file"]:not([webkitdirectory])') as HTMLInputElement;
    fireEvent.change(fileInput, { target: { files: [readded] } });

    await waitFor(() => {
      expect(appState.uploadQueue).toHaveLength(1);
      expect(appState.uploadQueue[0].id).not.toBe('orphan-old');
      expect(appState.uploadQueue[0].file).toBe(readded);
    });
  });

  it('does not pulse Part Progress blue when a multi-part upload is merely queued', async () => {
    appState.uploadQueue = [
      {
        id: 'queued-multi',
        filename: 'takeout-012.zip',
        fileSize: 2_000_000,
        chatId: -100222,
        chatName: 'Media Forum',
        status: 'queued',
        progress: 0,
        partProgress: 50,
        uploadedBytes: 0,
        speed: 0,
        eta: 0,
        currentPart: 1,
        totalParts: 2,
        transferredToServer: true,
        isTransferring: false,
      },
    ];

    const { container } = render(<UploaderView />);
    expect(screen.getByText('Queued in upload engine')).toBeInTheDocument();
    expect(container.querySelector('.bg-sky-400.animate-pulse')).toBeNull();
    expect(screen.queryByText(/50\.0%/)).not.toBeInTheDocument();
    await waitFor(() => {
      expect(apiMock.getConcurrency).toHaveBeenCalled();
    });
  });
});
