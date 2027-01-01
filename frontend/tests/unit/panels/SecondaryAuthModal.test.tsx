import { fireEvent, render, screen } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { SecondaryAuthStatus } from '@/types';

const apiMock = vi.hoisted(() => ({
  startAddTurboQrAuth: vi.fn(),
  getAddTurboQrStatus: vi.fn(),
  cancelAddTurboAuth: vi.fn().mockResolvedValue({}),
  sendAddTurboCode: vi.fn(),
  signInAddTurbo: vi.fn(),
  signInAddTurbo2FA: vi.fn(),
  importTurboSession: vi.fn(),
  disconnectSecondaryAccount: vi.fn(),
}));

vi.mock('@/services/api', () => ({
  api: apiMock,
}));

import { SecondaryAuthModal } from '@/components/SecondaryAuthModal';

const emptyStatus: SecondaryAuthStatus = {
  authenticated: false,
  primary_authenticated: true,
  max_extra_accounts: 2,
  accounts: [],
};

const connectedStatus: SecondaryAuthStatus = {
  authenticated: true,
  primary_authenticated: true,
  max_extra_accounts: 2,
  accounts: [
    {
      slot: 2,
      first_name: 'Turbo',
      last_name: 'Two',
      username: 'turbotwo',
      phone: '+10000000002',
    } as SecondaryAuthStatus['accounts'] extends Array<infer T> | undefined ? T : never,
  ],
};

describe('SecondaryAuthModal', () => {
  beforeEach(() => {
    apiMock.startAddTurboQrAuth.mockResolvedValue({
      status: 'pending',
      qr_image: 'data:image/png;base64,fake',
      expires_in: 60,
    });
    apiMock.getAddTurboQrStatus.mockResolvedValue({ status: 'pending' });
  });

  it('does not render dialog when closed', () => {
    const { container } = render(
      <SecondaryAuthModal
        open={false}
        onOpenChange={vi.fn()}
        status={emptyStatus}
        onSuccess={vi.fn()}
        addToast={vi.fn()}
      />,
    );
    expect(container.querySelector('[role="dialog"]')).not.toBeInTheDocument();
  });

  it('renders add mode with QR, Phone, and Session tabs and switches to session tab', async () => {
    render(
      <SecondaryAuthModal
        open={true}
        onOpenChange={vi.fn()}
        status={emptyStatus}
        initialMode="add"
        onSuccess={vi.fn()}
        addToast={vi.fn()}
      />,
    );

    const stringTab = screen.getByRole('button', { name: /^String$/i });
    fireEvent.click(stringTab);
    expect(await screen.findByLabelText(/Telethon StringSession/i)).toBeInTheDocument();
    expect(screen.getByRole('button', { name: /Link Secondary Account/i })).toBeDisabled();
  });

  it('renders manage mode showing connected secondary account', async () => {
    render(
      <SecondaryAuthModal
        open={true}
        onOpenChange={vi.fn()}
        status={connectedStatus}
        initialMode="manage"
        onSuccess={vi.fn()}
        addToast={vi.fn()}
      />,
    );

    expect(await screen.findByText('Turbo')).toBeInTheDocument();
    expect(screen.getByText(/@turbotwo/)).toBeInTheDocument();
  });
});
