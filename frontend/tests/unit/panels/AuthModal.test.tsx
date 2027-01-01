import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { AuthStatus } from '@/types';

const appState = vi.hoisted(() => ({
  isAuthModalOpen: true,
  setAuthModalOpen: vi.fn(),
  authStatus: { authenticated: false } as AuthStatus | null,
  refreshAuth: vi.fn().mockResolvedValue(undefined),
  addToast: vi.fn(),
}));

const apiMock = vi.hoisted(() => ({
  getSettings: vi.fn(),
  updateSettings: vi.fn().mockResolvedValue({}),
  startQrLogin: vi.fn(),
  getQrStatus: vi.fn(),
  cancelQrLogin: vi.fn().mockResolvedValue({}),
  sendCode: vi.fn(),
  signIn: vi.fn(),
  verify2FA: vi.fn(),
  getAuthStatus: vi.fn().mockResolvedValue({ authenticated: false }),
  logout: vi.fn(),
}));

vi.mock('@/context/AppContext', () => ({
  useApp: () => appState,
}));

vi.mock('@/services/api', () => ({
  api: apiMock,
}));

vi.mock('@/components/ApiCredentialsGuideModal', () => ({
  ApiCredentialsGuideModal: ({ open }: { open: boolean }) =>
    open ? <div data-testid="mock-api-guide" /> : null,
}));

import { AuthModal } from '@/components/AuthModal';

describe('AuthModal', () => {
  beforeEach(() => {
    appState.isAuthModalOpen = true;
    appState.authStatus = { authenticated: false } as AuthStatus;
    appState.setAuthModalOpen.mockReset();
    appState.refreshAuth.mockReset();
    appState.addToast.mockReset();
    apiMock.getSettings.mockResolvedValue({ TG_API_ID: '123456', TG_API_HASH: 'abc***' });
    apiMock.startQrLogin.mockResolvedValue({
      status: 'pending',
      qr_image: 'data:image/png;base64,fake',
      expires_in: 60,
    });
    apiMock.getQrStatus.mockResolvedValue({ status: 'pending' });
  });

  it('renders nothing when modal is closed', () => {
    appState.isAuthModalOpen = false;
    const { container } = render(<AuthModal />);
    expect(container.querySelector('[role="dialog"]')).not.toBeInTheDocument();
  });

  it('checks API config and switches to phone login form', async () => {
    render(<AuthModal />);
    await waitFor(() => {
      expect(apiMock.getSettings).toHaveBeenCalled();
    });

    const phoneBtn = await screen.findByRole('button', { name: /Phone/i });
    fireEvent.click(phoneBtn);

    expect(await screen.findByLabelText(/Phone Number/i)).toBeInTheDocument();
    expect(screen.getByRole('button', { name: /Send Verification Code/i })).toBeInTheDocument();
  });

  it('shows API credentials form when backend reports missing credentials', async () => {
    apiMock.getSettings.mockResolvedValue({ TG_API_ID: '', TG_API_HASH: '' });
    render(<AuthModal />);

    await waitFor(() => {
      expect(apiMock.getSettings).toHaveBeenCalled();
    });
    expect((await screen.findAllByText(/API Credentials/i)).length).toBeGreaterThanOrEqual(1);
  });
});
