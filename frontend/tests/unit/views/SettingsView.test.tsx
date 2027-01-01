import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { SettingsView } from '@/views/SettingsView';

const apiMock = vi.hoisted(() => ({
  listLanDevices: vi.fn(),
  getSettings: vi.fn(),
  updateSettings: vi.fn(),
  getMediaCacheStatus: vi.fn(),
  getSystemNetwork: vi.fn(),
  getOfflineSaverStatus: vi.fn(),
  getSecondaryAuthStatus: vi.fn(),
  getPlaybackDiagnostics: vi.fn(),
  checkAppUpdate: vi.fn(),
  setUpdatePreferences: vi.fn(),
  installAppUpdate: vi.fn(),
  restartApp: vi.fn(),
  toggleOfflineSaver: vi.fn(),
  toggleSecondaryTurbo: vi.fn(),
  clearMediaCache: vi.fn(),
  getAuthStatus: vi.fn(),
  createLanPairCode: vi.fn(),
  revokeLanDevice: vi.fn(),
}));

const appMock = vi.hoisted(() => ({
  authStatus: { authenticated: true, user: { name: 'Tester', username: 'tester' } },
  setAuthModalOpen: vi.fn(),
  refreshAuth: vi.fn().mockResolvedValue(undefined),
  theme: 'dark',
  setTheme: vi.fn(),
  addToast: vi.fn(),
}));

vi.mock('@/services/api', () => ({
  api: apiMock,
  ApiRequestError: class ApiRequestError extends Error {
    status: number;
    constructor(message: string, status = 500) {
      super(message);
      this.status = status;
    }
  },
  toContextualError: (e: unknown, title = 'Error') => ({
    title,
    message: e instanceof Error ? e.message : String(e),
  }),
}));

vi.mock('@/context/AppContext', () => ({
  useApp: () => appMock,
}));

vi.mock('@/services/telemetry', () => ({
  isTelemetryEnabled: () => false,
  setTelemetryEnabled: vi.fn(),
}));

vi.mock('@/components/SecondaryAuthModal', () => ({
  SecondaryAuthModal: () => null,
}));

describe('SettingsView', () => {
  beforeEach(() => {
    localStorage.clear();
    Object.values(apiMock).forEach((fn) => fn.mockReset());
    appMock.setAuthModalOpen.mockReset();
    appMock.refreshAuth.mockClear();
    appMock.setTheme.mockReset();
    appMock.addToast.mockReset();

    apiMock.listLanDevices.mockResolvedValue({ devices: [] });
    apiMock.getSettings.mockResolvedValue({
      TMDB_API_KEY: '',
      OMDB_API_KEY: '',
      MDBLIST_API_KEY: '',
      configured: { TMDB_API_KEY: false, OMDB_API_KEY: false, MDBLIST_API_KEY: false },
    });
    apiMock.getMediaCacheStatus.mockResolvedValue({ total_mb: 12.5, file_count: 4 });
    apiMock.getSystemNetwork.mockResolvedValue({ local_ip: '127.0.0.1', port: 8000 });
    apiMock.getOfflineSaverStatus.mockResolvedValue({ enabled: false });
    apiMock.getSecondaryAuthStatus.mockResolvedValue({ authenticated: false, accounts: [] });
    apiMock.getPlaybackDiagnostics.mockResolvedValue({ status: 'ok' });
    apiMock.checkAppUpdate.mockResolvedValue({ current_version: '19.0.0', update_available: false });
    apiMock.getAuthStatus.mockResolvedValue({ authenticated: true });
  });

  it('renders settings navigation and loads default status panels', async () => {
    render(<SettingsView />);

    expect(screen.getByRole('button', { name: 'Playback' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Telegram accounts' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Releases & Metadata' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Storage & offline' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Devices & pairing' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Appearance' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'System' })).toBeInTheDocument();

    await waitFor(() => {
      expect(apiMock.listLanDevices).toHaveBeenCalled();
      expect(apiMock.getMediaCacheStatus).toHaveBeenCalled();
      expect(apiMock.getSystemNetwork).toHaveBeenCalled();
    });
  });

  it('switches to Releases & Metadata section and loads API key settings', async () => {
    render(<SettingsView />);

    fireEvent.click(screen.getByRole('button', { name: 'Releases & Metadata' }));

    await waitFor(() => {
      expect(apiMock.getSettings).toHaveBeenCalled();
    });
    expect(screen.getByText(/TMDB API Key/i)).toBeInTheDocument();
  });

  it('switches to Appearance section and allows changing theme', async () => {
    render(<SettingsView />);

    fireEvent.click(screen.getByRole('button', { name: 'Appearance' }));

    await waitFor(() => {
      expect(screen.getAllByText(/Theme/i).length).toBeGreaterThan(0);
    });

    const lightBtn = screen.getByRole('button', { name: /Light/i });
    fireEvent.click(lightBtn);
    expect(appMock.setTheme).toHaveBeenCalledWith('light');
  });
});
