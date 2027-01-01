import { act, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { NetworkWatchdogBanner } from '@/components/NetworkWatchdogBanner';

const socketState = vi.hoisted(() => ({
  isConnected: true,
  networkListeners: new Set<(data: { online: boolean; reason?: string; ip?: string }) => void>(),
  connListeners: new Set<(connected: boolean) => void>(),
  reconnectWithToken: vi.fn(),
  requestQueueSnapshot: vi.fn(),
}));

vi.mock('@/services/socket', () => ({
  socketService: {
    get isConnected() {
      return socketState.isConnected;
    },
    onNetworkStatus: vi.fn((cb: (data: { online: boolean; reason?: string; ip?: string }) => void) => {
      socketState.networkListeners.add(cb);
      return () => socketState.networkListeners.delete(cb);
    }),
    onConnectionChange: vi.fn((cb: (connected: boolean) => void) => {
      socketState.connListeners.add(cb);
      return () => socketState.connListeners.delete(cb);
    }),
    reconnectWithToken: socketState.reconnectWithToken,
    requestQueueSnapshot: socketState.requestQueueSnapshot,
  },
}));

const apiMock = vi.hoisted(() => ({
  getStoredToken: vi.fn(() => 'test-token'),
  getAuthStatus: vi.fn().mockResolvedValue({ authenticated: true }),
}));

vi.mock('@/services/api', () => ({
  api: apiMock,
}));

function setNavigatorOnline(value: boolean) {
  Object.defineProperty(navigator, 'onLine', {
    value,
    configurable: true,
  });
}

describe('NetworkWatchdogBanner', () => {
  beforeEach(() => {
    vi.useFakeTimers();
    setNavigatorOnline(true);
    socketState.isConnected = true;
    socketState.networkListeners.clear();
    socketState.connListeners.clear();
    socketState.reconnectWithToken.mockClear();
    socketState.requestQueueSnapshot.mockClear();
    apiMock.getStoredToken.mockReturnValue('test-token');
    apiMock.getAuthStatus.mockResolvedValue({ authenticated: true });
  });

  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
  });

  it('stays hidden when network and diagnostics are healthy', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue({
        ok: true,
        json: async () => ({
          online: true,
          backend_ok: true,
          telegram_connected: true,
          telegram_state: 'connected',
          rust_healthy: true,
          lan_ip: '192.168.1.5',
        }),
      }),
    );

    const { container } = render(<NetworkWatchdogBanner />);

    await act(async () => {
      await vi.advanceTimersByTimeAsync(500);
    });

    expect(container.firstChild).toBeNull();
  });

  it('shows simplified 2-column grid without OFFLINE FOR badge after debounce and dismisses to pill', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue({
        ok: true,
        json: async () => ({
          online: false,
          backend_ok: true,
          telegram_connected: false,
          telegram_state: 'reconnecting',
          telegram_reconnect_attempts: 2,
          rust_healthy: true,
          lan_ip: '192.168.1.5',
        }),
      }),
    );

    render(<NetworkWatchdogBanner />);

    await act(async () => {
      await vi.advanceTimersByTimeAsync(500);
    });
    // Still inside debounce window
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();

    await act(async () => {
      await vi.advanceTimersByTimeAsync(2600);
    });

    const dialog = screen.getByRole('dialog');
    expect(dialog).toBeInTheDocument();
    expect(screen.getByText('Network Disconnected')).toBeInTheDocument();
    expect(screen.queryByText(/OFFLINE FOR/i)).not.toBeInTheDocument();

    // Verify simplified 2-column diagnostic grid
    const grid = dialog.querySelector('.grid');
    expect(grid?.className).toContain('grid-cols-1');
    expect(grid?.className).toContain('sm:grid-cols-2');

    expect(screen.getByText('Internet')).toBeInTheDocument();
    expect(screen.getByText('Offline')).toBeInTheDocument();
    expect(screen.getByText('LAN IP')).toBeInTheDocument();
    expect(screen.getByText('Assigned')).toBeInTheDocument();
    expect(screen.getByText('Backend API')).toBeInTheDocument();
    expect(screen.getByText('Reachable')).toBeInTheDocument();
    expect(screen.getByText('Realtime')).toBeInTheDocument();
    expect(screen.getByText('Telegram')).toBeInTheDocument();
    expect(screen.getByText('Reconnecting')).toBeInTheDocument();
    expect(screen.getByText('Rust Core')).toBeInTheDocument();
    expect(screen.getByText('Healthy')).toBeInTheDocument();

    // Dismiss to compact pill
    fireEvent.click(screen.getByRole('button', { name: 'Dismiss' }));
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Details' })).toBeInTheDocument();

    // Reopen dialog
    fireEvent.click(screen.getByRole('button', { name: 'Details' }));
    expect(screen.getByRole('dialog')).toBeInTheDocument();
  });

  it('reconnects on click and shows only the Network Reconnected pill on recovery', async () => {
    let shouldRecover = false;
    const fetchMock = vi.fn().mockImplementation(async (url: string) => {
      if (url === '/api/system/network/reconnect' && shouldRecover) {
        return {
          ok: true,
          json: async () => ({
            online: true,
            backend_ok: true,
            telegram_connected: true,
            telegram_state: 'connected',
            rust_healthy: false,
          }),
        };
      }
      return {
        ok: true,
        json: async () => ({
          online: true,
          backend_ok: true,
          telegram_connected: false,
          telegram_state: 'offline',
          rust_healthy: false,
        }),
      };
    });
    vi.stubGlobal('fetch', fetchMock);

    render(<NetworkWatchdogBanner />);

    await act(async () => {
      await vi.advanceTimersByTimeAsync(500);
    });
    await act(async () => {
      await vi.advanceTimersByTimeAsync(2600);
    });

    expect(screen.getByText('Telegram Connection Lost')).toBeInTheDocument();
    expect(screen.getByText('Disconnected')).toBeInTheDocument();
    expect(screen.getByText('Unavailable')).toBeInTheDocument();

    shouldRecover = true;
    await act(async () => {
      fireEvent.click(screen.getByRole('button', { name: /Reconnect Now/i }));
      await Promise.resolve();
    });

    expect(fetchMock).toHaveBeenCalledWith(
      '/api/system/network/reconnect',
      expect.objectContaining({ method: 'POST' }),
    );
    expect(socketState.requestQueueSnapshot).toHaveBeenCalled();

    // Recovery pill only
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    const pillText = screen.getByText('Network Reconnected');
    expect(pillText).toBeInTheDocument();
    expect(screen.queryByText(/OFFLINE FOR/i)).not.toBeInTheDocument();

    // Pill auto-hides after 3500ms
    await act(async () => {
      await vi.advanceTimersByTimeAsync(3600);
    });
    expect(screen.queryByText('Network Reconnected')).not.toBeInTheDocument();
  });

  it('falls back to api.getAuthStatus when diagnostics fetch fails', async () => {
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new Error('Network down')));
    apiMock.getAuthStatus.mockRejectedValue(new Error('Backend down'));

    render(<NetworkWatchdogBanner />);

    await act(async () => {
      await vi.advanceTimersByTimeAsync(500);
    });
    await act(async () => {
      await vi.advanceTimersByTimeAsync(2600);
    });

    expect(apiMock.getAuthStatus).toHaveBeenCalled();
    expect(screen.getByText('Backend API Unreachable')).toBeInTheDocument();
    expect(screen.getByText('Unreachable')).toBeInTheDocument();
  });

  it('renders Disconnected (not Reconnecting) when telegram_state is disconnected', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue({
        ok: true,
        json: async () => ({
          online: true,
          backend_ok: true,
          telegram_connected: false,
          telegram_state: 'disconnected',
          rust_healthy: true,
        }),
      }),
    );

    render(<NetworkWatchdogBanner />);

    await act(async () => {
      await vi.advanceTimersByTimeAsync(500);
    });
    await act(async () => {
      await vi.advanceTimersByTimeAsync(2600);
    });

    expect(screen.getByText('Telegram Connection Lost')).toBeInTheDocument();
    expect(screen.getByText('Disconnected')).toBeInTheDocument();
    expect(screen.queryByText('Reconnecting')).not.toBeInTheDocument();
  });
});
