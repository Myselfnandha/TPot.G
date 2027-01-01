import { act, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ErrorBoundary } from '@/components/ErrorBoundary';

const copyMock = vi.hoisted(() => vi.fn().mockResolvedValue(true));

vi.mock('@/lib/clipboard', () => ({
  safeCopyToClipboard: copyMock,
}));

function ProblemChild({ shouldThrow }: { shouldThrow: boolean }) {
  if (shouldThrow) {
    throw new Error('Boom render failure');
  }
  return <div>Healthy Child</div>;
}

describe('ErrorBoundary', () => {
  beforeEach(() => {
    vi.spyOn(console, 'error').mockImplementation(() => {});
  });

  afterEach(() => {
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  it('renders children when there is no error', () => {
    render(
      <ErrorBoundary context="Cinema">
        <ProblemChild shouldThrow={false} />
      </ErrorBoundary>,
    );
    expect(screen.getByText('Healthy Child')).toBeInTheDocument();
  });

  it('catches render errors, shows alert, and resets on Retry', () => {
    const onReset = vi.fn();
    let shouldThrow = true;

    const { rerender } = render(
      <ErrorBoundary context="Downloads" onReset={onReset} compact>
        <ProblemChild shouldThrow={shouldThrow} />
      </ErrorBoundary>,
    );

    const alert = screen.getByRole('alert');
    expect(alert).toBeInTheDocument();
    expect(screen.getByText('Component Error')).toBeInTheDocument();
    expect(screen.getByText('Downloads')).toBeInTheDocument();
    expect(screen.getByText('Boom render failure')).toBeInTheDocument();
    expect(screen.getByText('Diagnostic context')).toBeInTheDocument();

    shouldThrow = false;
    rerender(
      <ErrorBoundary context="Downloads" onReset={onReset} compact>
        <ProblemChild shouldThrow={shouldThrow} />
      </ErrorBoundary>,
    );

    fireEvent.click(screen.getByRole('button', { name: /Retry Downloads/i }));
    expect(onReset).toHaveBeenCalledTimes(1);
    expect(screen.getByText('Healthy Child')).toBeInTheDocument();
  });

  it('copies diagnostic details and toggles Copied state', async () => {
    vi.useFakeTimers();

    render(
      <ErrorBoundary context="Queue">
        <ProblemChild shouldThrow />
      </ErrorBoundary>,
    );

    await act(async () => {
      fireEvent.click(screen.getByRole('button', { name: /Copy details/i }));
      await Promise.resolve();
    });

    expect(copyMock).toHaveBeenCalledTimes(1);
    expect(copyMock.mock.calls[0][0]).toContain('Context: Queue');
    expect(copyMock.mock.calls[0][0]).toContain('Boom render failure');
    expect(screen.getByText('Copied')).toBeInTheDocument();

    act(() => {
      vi.advanceTimersByTime(1700);
    });
    expect(screen.getByText('Copy details')).toBeInTheDocument();
  });
});
