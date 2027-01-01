import { render, screen } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { AuthStatus } from '@/types';

const appState = vi.hoisted(() => ({
  activeTab: 'dashboard' as 'dashboard' | 'uploader' | 'sniffer' | 'history' | 'cinema' | 'settings' | 'releases',
  theme: 'default',
  isLocalNoAuth: true,
  authStatus: { authenticated: true } as AuthStatus | null,
  setAuthModalOpen: vi.fn(),
  refreshV3User: vi.fn().mockResolvedValue(undefined),
  isAuthLoading: false,
  authError: null as string | null,
  isBackendConnected: true,
  setIsBackendConnected: vi.fn(),
}));

vi.mock('@/context/AppContext', () => ({
  AppProvider: ({ children }: { children: React.ReactNode }) => <>{children}</>,
  useApp: () => appState,
}));

vi.mock('@/components/Header', () => ({
  Header: () => <header data-testid="mock-header">Header</header>,
}));
vi.mock('@/components/NetworkWatchdogBanner', () => ({
  NetworkWatchdogBanner: () => null,
}));
vi.mock('@/components/FloodWaitBanner', () => ({
  FloodWaitBanner: () => null,
}));
vi.mock('@/components/AuthModal', () => ({
  AuthModal: () => <div data-testid="mock-auth-modal" />,
}));
vi.mock('@/components/DeviceAuthGateModal', () => ({
  DeviceAuthGateModal: ({ isOpen }: { isOpen: boolean }) =>
    isOpen ? <div data-testid="mock-device-gate" /> : null,
}));
vi.mock('@/components/ToastContainer', () => ({
  ToastContainer: () => <div data-testid="mock-toasts" />,
}));
vi.mock('@/components/ErrorBoundary', () => ({
  ErrorBoundary: ({ children }: { children: React.ReactNode }) => <>{children}</>,
}));
vi.mock('@/views/ManagementDashboardView', () => ({
  ManagementDashboardView: () => <div data-testid="mock-dashboard-view">Dashboard View</div>,
}));
vi.mock('@/views/CinemaView', () => ({
  CinemaView: () => <div data-testid="mock-cinema-view">Cinema View</div>,
}));
vi.mock('@/views/SettingsView', () => ({
  SettingsView: () => <div data-testid="mock-settings-view">Settings View</div>,
}));
vi.mock('@/views/ReleasesView', () => ({
  ReleasesView: () => <div data-testid="mock-releases-view">Releases View</div>,
}));
vi.mock('@/services/api', () => ({
  api: {
    getDeviceAuthStatus: vi.fn().mockResolvedValue({ auth_required: false, authenticated: true }),
    onAuthRequired: vi.fn(() => () => {}),
    getAuthStatus: vi.fn().mockResolvedValue({ authenticated: true }),
  },
}));

import App from '@/App';

describe('App', () => {
  beforeEach(() => {
    appState.activeTab = 'dashboard';
    appState.isLocalNoAuth = true;
    appState.authStatus = { authenticated: true } as AuthStatus;
    appState.isAuthLoading = false;
    appState.authError = null;
    appState.isBackendConnected = true;
    appState.setAuthModalOpen.mockReset();
  });

  it('renders loading screen while auth initializes', () => {
    appState.isAuthLoading = true;
    render(<App />);
    expect(screen.getByText('Initializing TPot.G...')).toBeInTheDocument();
    expect(screen.getByRole('progressbar', { name: /initialization progress/i })).toBeInTheDocument();
  });

  it('renders header, dashboard view, and global overlays when authenticated', async () => {
    render(<App />);
    expect(screen.getByTestId('mock-header')).toBeInTheDocument();
    expect(await screen.findByTestId('mock-dashboard-view')).toBeInTheDocument();
    expect(screen.getByTestId('mock-auth-modal')).toBeInTheDocument();
    expect(screen.getByTestId('mock-toasts')).toBeInTheDocument();
  });

  it('gates cinema view behind Telegram login when unauthenticated', () => {
    appState.activeTab = 'cinema';
    appState.authStatus = { authenticated: false } as AuthStatus;
    render(<App />);
    expect(screen.getByText('Telegram login required')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: /Connect Telegram/i })).toBeInTheDocument();
    expect(appState.setAuthModalOpen).toHaveBeenCalledWith(true);
  });

  it('shows backend disconnected overlay when backend is unreachable', () => {
    appState.isBackendConnected = false;
    render(<App />);
    expect(screen.getByText('Backend Disconnected')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: /Reconnect/i })).toBeInTheDocument();
  });
});
