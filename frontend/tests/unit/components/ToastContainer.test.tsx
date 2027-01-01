import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { ToastContainer } from '@/components/ToastContainer';

const mockUseApp = vi.hoisted(() => vi.fn());

vi.mock('@/context/AppContext', () => ({
  useApp: mockUseApp,
}));

describe('ToastContainer', () => {
  it('renders nothing when there are no toasts', () => {
    mockUseApp.mockReturnValue({ toasts: [], removeToast: vi.fn() });
    const { container } = render(<ToastContainer />);
    expect(container.firstChild).toBeNull();
  });

  it('renders all toast variants with live region and dismisses on click', () => {
    const removeToast = vi.fn();
    mockUseApp.mockReturnValue({
      toasts: [
        { id: '1', type: 'info', title: 'Info', message: 'Syncing...' },
        { id: '2', type: 'success', title: 'Done', message: 'Saved!' },
        { id: '3', type: 'warning', title: 'Warn', message: 'Slow network' },
        { id: '4', type: 'error', message: 'Failed to load' },
      ],
      removeToast,
    });

    render(<ToastContainer />);

    const region = screen.getByRole('status');
    expect(region).toHaveAttribute('aria-live', 'polite');

    expect(screen.getByText('Info')).toBeInTheDocument();
    expect(screen.getByText('Syncing...')).toBeInTheDocument();
    expect(screen.getByText('Done')).toBeInTheDocument();
    expect(screen.getByText('Saved!')).toBeInTheDocument();
    expect(screen.getByText('Warn')).toBeInTheDocument();
    expect(screen.getByText('Slow network')).toBeInTheDocument();
    expect(screen.getByText('Failed to load')).toBeInTheDocument();

    const dismissButtons = screen.getAllByRole('button', { name: 'Dismiss notification' });
    expect(dismissButtons).toHaveLength(4);

    fireEvent.click(dismissButtons[1]);
    expect(removeToast).toHaveBeenCalledWith('2');
  });
});
