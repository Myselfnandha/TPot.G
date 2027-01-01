import { act, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { FloodWaitBanner } from '@/components/FloodWaitBanner';

const mockUseApp = vi.hoisted(() => vi.fn());

vi.mock('@/context/AppContext', () => ({
  useApp: mockUseApp,
}));

describe('FloodWaitBanner', () => {
  beforeEach(() => {
    vi.useFakeTimers();
  });

  afterEach(() => {
    vi.useRealTimers();
  });

  it('renders nothing when floodWait is inactive or zero seconds', () => {
    mockUseApp.mockReturnValue({ floodWait: null });
    const { container, rerender } = render(<FloodWaitBanner />);
    expect(container.firstChild).toBeNull();

    mockUseApp.mockReturnValue({ floodWait: { active: false, seconds: 10 } });
    rerender(<FloodWaitBanner />);
    expect(container.firstChild).toBeNull();

    mockUseApp.mockReturnValue({ floodWait: { active: true, seconds: 0 } });
    rerender(<FloodWaitBanner />);
    expect(container.firstChild).toBeNull();
  });

  it('counts down active flood wait and hides when it reaches zero', () => {
    mockUseApp.mockReturnValue({ floodWait: { active: true, seconds: 3 } });
    const { container } = render(<FloodWaitBanner />);

    expect(screen.getByText('Telegram MTProto Cooldown Active')).toBeInTheDocument();
    expect(screen.getByText('3s')).toBeInTheDocument();

    act(() => {
      vi.advanceTimersByTime(1000);
    });
    expect(screen.getByText('2s')).toBeInTheDocument();

    act(() => {
      vi.advanceTimersByTime(2000);
    });
    expect(container.firstChild).toBeNull();
  });

  it('resets countdown when floodWait updates', () => {
    mockUseApp.mockReturnValue({ floodWait: { active: true, seconds: 5 } });
    const { rerender } = render(<FloodWaitBanner />);
    expect(screen.getByText('5s')).toBeInTheDocument();

    act(() => {
      vi.advanceTimersByTime(2000);
    });
    expect(screen.getByText('3s')).toBeInTheDocument();

    mockUseApp.mockReturnValue({ floodWait: { active: true, seconds: 12 } });
    rerender(<FloodWaitBanner />);
    expect(screen.getByText('12s')).toBeInTheDocument();
  });
});
