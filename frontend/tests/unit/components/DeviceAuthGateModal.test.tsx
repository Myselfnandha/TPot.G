import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { DeviceAuthGateModal } from '@/components/DeviceAuthGateModal';

const apiMock = vi.hoisted(() => ({
  pairLanDevice: vi.fn(),
}));

const socketMock = vi.hoisted(() => ({
  refreshConnection: vi.fn(),
}));

const appMock = vi.hoisted(() => ({
  addToast: vi.fn(),
  refreshV3User: vi.fn(),
}));

vi.mock('@/services/api', () => ({
  api: apiMock,
}));

vi.mock('@/services/socket', () => ({
  socketService: socketMock,
}));

vi.mock('@/context/AppContext', () => ({
  useApp: () => appMock,
}));

describe('DeviceAuthGateModal', () => {
  beforeEach(() => {
    apiMock.pairLanDevice.mockReset();
    socketMock.refreshConnection.mockReset();
    appMock.addToast.mockReset();
    appMock.refreshV3User.mockReset();
    appMock.refreshV3User.mockResolvedValue(undefined);
  });

  it('strips non-digits, caps at 6 digits, and keeps submit disabled until 6 digits are entered', () => {
    render(<DeviceAuthGateModal isOpen onSuccess={vi.fn()} />);

    const input = screen.getByLabelText(/6-Digit Pairing Code/i) as HTMLInputElement;
    const submitBtn = screen.getByRole('button', { name: /Pair This Device/i });

    expect(submitBtn).toBeDisabled();

    fireEvent.change(input, { target: { value: '12a34b' } });
    expect(input.value).toBe('1234');
    expect(submitBtn).toBeDisabled();

    fireEvent.change(input, { target: { value: '123456789' } });
    expect(input.value).toBe('123456');
    expect(submitBtn).toBeEnabled();
  });

  it('shows validation error when form is submitted empty', () => {
    render(<DeviceAuthGateModal isOpen onSuccess={vi.fn()} />);

    const form = screen.getByLabelText(/6-Digit Pairing Code/i).closest('form')!;
    fireEvent.submit(form);

    expect(
      screen.getByText('Please enter the 6-digit pairing code from your host device.'),
    ).toBeInTheDocument();
    expect(apiMock.pairLanDevice).not.toHaveBeenCalled();
  });

  it('pairs device successfully, refreshes socket and user, shows toast, and calls onSuccess', async () => {
    apiMock.pairLanDevice.mockResolvedValueOnce({ success: true });
    const onSuccess = vi.fn();

    render(<DeviceAuthGateModal isOpen onSuccess={onSuccess} />);

    fireEvent.change(screen.getByLabelText(/6-Digit Pairing Code/i), {
      target: { value: '654321' },
    });
    fireEvent.click(screen.getByRole('button', { name: /Pair This Device/i }));

    await waitFor(() => {
      expect(apiMock.pairLanDevice).toHaveBeenCalledWith('654321');
      expect(socketMock.refreshConnection).toHaveBeenCalledTimes(1);
      expect(appMock.addToast).toHaveBeenCalledWith(
        expect.objectContaining({ type: 'success', title: 'Device Paired' }),
      );
      expect(appMock.refreshV3User).toHaveBeenCalledTimes(1);
      expect(onSuccess).toHaveBeenCalledTimes(1);
    });
  });

  it('shows backend error message when pairing returns success: false', async () => {
    apiMock.pairLanDevice.mockResolvedValueOnce({ success: false, message: 'Code expired' });
    const onSuccess = vi.fn();

    render(<DeviceAuthGateModal isOpen onSuccess={onSuccess} />);

    const input = screen.getByLabelText(/6-Digit Pairing Code/i);
    fireEvent.change(input, { target: { value: '111222' } });
    fireEvent.click(screen.getByRole('button', { name: /Pair This Device/i }));

    expect(await screen.findByText('Code expired')).toBeInTheDocument();
    expect(onSuccess).not.toHaveBeenCalled();

    // Typing clears the error
    fireEvent.change(input, { target: { value: '111223' } });
    expect(screen.queryByText('Code expired')).not.toBeInTheDocument();
  });

  it('handles thrown API error gracefully', async () => {
    apiMock.pairLanDevice.mockRejectedValueOnce(new Error('Network unreachable'));

    render(<DeviceAuthGateModal isOpen onSuccess={vi.fn()} />);

    fireEvent.change(screen.getByLabelText(/6-Digit Pairing Code/i), {
      target: { value: '999888' },
    });
    fireEvent.click(screen.getByRole('button', { name: /Pair This Device/i }));

    expect(await screen.findByText('Network unreachable')).toBeInTheDocument();
  });
});
