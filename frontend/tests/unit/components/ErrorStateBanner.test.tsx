import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { ErrorStateBanner } from '@/components/ErrorStateBanner';

describe('ErrorStateBanner', () => {
  it('renders default title, context, status, message, endpoint, timestamp, and retry button', () => {
    const onRetry = vi.fn();
    render(
      <ErrorStateBanner
        error={{
          context: 'Library',
          message: 'Network timeout',
          status: 504,
          endpoint: '/api/library',
          timestamp: '2026-12-31T12:00:00Z',
        }}
        onRetry={onRetry}
        retryLabel="Try Again"
        actions={<button type="button">Details</button>}
      />,
    );

    expect(screen.getByRole('alert')).toBeInTheDocument();
    expect(screen.getByText('Request Failed')).toBeInTheDocument();
    expect(screen.getByText('Library')).toBeInTheDocument();
    expect(screen.getByText('HTTP 504')).toBeInTheDocument();
    expect(screen.getByText('Network timeout')).toBeInTheDocument();
    expect(screen.getByText('/api/library • 2026-12-31T12:00:00Z')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Details' })).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: 'Try Again' }));
    expect(onRetry).toHaveBeenCalledTimes(1);
  });

  it('uses custom title and omits HTTP badge when status is absent or zero', () => {
    render(
      <ErrorStateBanner
        error={{
          title: 'Sync Error',
          context: 'Queue',
          message: 'Unable to connect',
          status: 0,
        }}
        compact
      />,
    );

    expect(screen.getByText('Sync Error')).toBeInTheDocument();
    expect(screen.queryByText(/HTTP/)).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Retry' })).not.toBeInTheDocument();
    expect(screen.getByRole('alert').className).toContain('p-2.5');
  });
});
