import { beforeEach, describe, expect, it, vi } from 'vitest';

const handlers = new Map<string, Array<(...args: any[]) => void>>();
const managerHandlers = new Map<string, Array<(...args: any[]) => void>>();

const mockSocket = {
  on: vi.fn((event: string, fn: (...args: any[]) => void) => {
    const list = handlers.get(event) || [];
    list.push(fn);
    handlers.set(event, list);
  }),
  emit: vi.fn(),
  disconnect: vi.fn(),
  auth: {} as Record<string, unknown>,
  io: {
    opts: {} as Record<string, unknown>,
    on: vi.fn((event: string, fn: (...args: any[]) => void) => {
      const list = managerHandlers.get(event) || [];
      list.push(fn);
      managerHandlers.set(event, list);
    }),
  },
};

const ioMock = vi.fn(() => mockSocket);

vi.mock('socket.io-client', () => ({
  io: (...args: any[]) => ioMock(...args),
}));

let storedToken = 'initial_tok';
const tokenChangeListeners = new Set<(t: string) => void>();

vi.mock('@/services/api', () => ({
  api: {
    getStoredToken: () => storedToken,
    onTokenChange: (fn: (t: string) => void) => {
      tokenChangeListeners.add(fn);
      return () => tokenChangeListeners.delete(fn);
    },
  },
}));

function trigger(event: string, ...args: any[]) {
  const list = handlers.get(event) || [];
  list.forEach((fn) => fn(...args));
}

describe('socketService', () => {
  let socketService: typeof import('@/services/socket').socketService;

  beforeEach(async () => {
    vi.resetModules();
    handlers.clear();
    managerHandlers.clear();
    tokenChangeListeners.clear();
    mockSocket.on.mockClear();
    mockSocket.emit.mockClear();
    mockSocket.disconnect.mockClear();
    mockSocket.io.on.mockClear();
    ioMock.mockClear();
    storedToken = 'initial_tok';

    const mod = await import('@/services/socket');
    socketService = mod.socketService;
  });

  it('initializes socket once, passes auth token, and emits queue_get on connect', () => {
    const connListener = vi.fn();
    socketService.onConnectionChange(connListener);
    expect(connListener).toHaveBeenCalledWith(false);

    socketService.init();
    socketService.init(); // duplicate init should be a no-op
    expect(ioMock).toHaveBeenCalledTimes(1);
    expect(ioMock).toHaveBeenCalledWith(
      expect.objectContaining({
        path: '/socket.io',
        auth: { token: 'initial_tok', apiKey: 'initial_tok' },
      })
    );

    trigger('connect');
    expect(socketService.isConnected).toBe(true);
    expect(connListener).toHaveBeenCalledWith(true);
    expect(mockSocket.emit).toHaveBeenCalledWith('queue_get');

    trigger('disconnect');
    expect(socketService.isConnected).toBe(false);
    expect(connListener).toHaveBeenCalledWith(false);
  });

  it('deduplicates sync events by event_id and tracks highest seq', () => {
    const onNew = vi.fn();
    const unsub = socketService.onChatMessageNew(onNew);
    socketService.init();

    const ev = { event_id: 'evt-1', seq: 10, message: { id: 1, text: 'hi' } };
    trigger('chat:message_new', ev);
    trigger('chat:message_new', ev);
    expect(onNew).toHaveBeenCalledTimes(1);
    expect(socketService.lastAppliedSeq).toBe(10);

    unsub();
    trigger('chat:message_new', { event_id: 'evt-2', seq: 11, message: { id: 2 } });
    expect(onNew).toHaveBeenCalledTimes(1);
    expect(socketService.lastAppliedSeq).toBe(11);
  });

  it('resets seq tracking on account change and notifies listeners', () => {
    const onAccountChanged = vi.fn();
    socketService.onSyncAccountChanged(onAccountChanged);
    socketService.init();

    trigger('sync:hello', { account_id: 'acc_1' });
    expect(socketService.activeAccountId).toBe('acc_1');
    trigger('chat:message_new', { event_id: 'e1', seq: 50, message: { id: 1 } });
    expect(socketService.lastAppliedSeq).toBe(50);

    trigger('sync:account_changed', { account_id: 'acc_2', reason: 'switch' });
    expect(socketService.activeAccountId).toBe('acc_2');
    expect(socketService.lastAppliedSeq).toBe(0);
    expect(onAccountChanged).toHaveBeenCalledWith({ account_id: 'acc_2', reason: 'switch' });
  });

  it('replays sync batches, continues when has_more is true, and emits reconcile_required', () => {
    const onMsg = vi.fn();
    const onReconcile = vi.fn();
    socketService.onChatMessageNew(onMsg);
    socketService.onSyncReconcileRequired(onReconcile);
    socketService.init();
    trigger('connect');

    socketService.emitSyncResume(5);
    expect(mockSocket.emit).toHaveBeenCalledWith('sync_resume', {
      since_seq: 5,
      account_id: 'default',
    });

    trigger('sync:replay_batch', {
      events: [{ event_name: 'chat:message_new', event_id: 'r1', seq: 6, message: { id: 6 } }],
      next_seq: 6,
      has_more: true,
    });
    expect(onMsg).toHaveBeenCalledTimes(1);
    expect(mockSocket.emit).toHaveBeenCalledWith('sync_resume', {
      since_seq: 6,
      account_id: 'default',
    });

    trigger('sync:replay_batch', {
      events: [],
      next_seq: 6,
      latest_seq: 8,
      has_more: false,
    });
    expect(socketService.lastAppliedSeq).toBe(8);

    trigger('sync:replay_batch', { reconcile_required: true });
    expect(onReconcile).toHaveBeenCalledTimes(1);
  });

  it('reconnects when stored token changes', () => {
    socketService.init();
    expect(ioMock).toHaveBeenCalledTimes(1);

    storedToken = 'new_tok';
    tokenChangeListeners.forEach((fn) => fn('new_tok'));
    expect(mockSocket.disconnect).toHaveBeenCalledTimes(1);
    expect(ioMock).toHaveBeenCalledTimes(2);
    expect(ioMock).toHaveBeenLastCalledWith(
      expect.objectContaining({
        auth: { token: 'new_tok', apiKey: 'new_tok' },
      })
    );
  });

  it('dispatches telemetry, queue, sniffer, floodwait, network, and series events', () => {
    const onTelemetry = vi.fn();
    const onSniffer = vi.fn();
    const onFlood = vi.fn();
    const onNet = vi.fn();
    const onEpisode = vi.fn();

    socketService.onTelemetry(onTelemetry);
    socketService.onSnifferFeed(onSniffer);
    socketService.onFloodWait(onFlood);
    socketService.onNetworkStatus(onNet);
    socketService.onSeriesEpisode(onEpisode);
    socketService.init();

    trigger('telemetry:stats', { speed: 123 });
    trigger('sniffer:feed_snapshot', [{ id: 1 }, { id: 2 }]);
    trigger('floodwait:status', { active: true, seconds: 15 });
    trigger('network:status', { online: false });
    trigger('series_tracker:episode_detected', { title: 'Ep 1' });

    expect(onTelemetry).toHaveBeenCalledWith({ speed: 123 });
    expect(onSniffer).toHaveBeenCalledTimes(2);
    expect(onFlood).toHaveBeenCalledWith({ active: true, seconds: 15 });
    expect(onNet).toHaveBeenCalledWith({ online: false });
    expect(onEpisode).toHaveBeenCalledWith({ title: 'Ep 1' });
  });
});
