import { render, screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import {
  QrExpiryBar,
  QrScannedOverlay,
  TwoFactorStatusBanner,
} from '@/components/QrStatusIndicator';

describe('QrExpiryBar', () => {
  it('renders emerald, amber, and rose states based on remaining seconds', () => {
    const { container, rerender } = render(
      <QrExpiryBar remainingSecs={20} totalSecs={30} progressPct={66} />,
    );
    expect(screen.getByText('20s')).toBeInTheDocument();
    expect(container.querySelector('.bg-emerald-500')).toBeInTheDocument();

    rerender(<QrExpiryBar remainingSecs={8} totalSecs={30} progressPct={27} />);
    expect(screen.getByText('8s')).toBeInTheDocument();
    expect(container.querySelector('.bg-amber-500')).toBeInTheDocument();

    rerender(<QrExpiryBar remainingSecs={3} totalSecs={30} progressPct={10} />);
    expect(screen.getByText('3s')).toBeInTheDocument();
    expect(container.querySelector('.bg-rose-500')).toBeInTheDocument();
  });

  it('renders scanned badge instead of countdown bar when scanned is true', () => {
    render(<QrExpiryBar remainingSecs={12} totalSecs={30} progressPct={40} scanned />);
    expect(screen.getByText(/QR Scanned — Verifying session/i)).toBeInTheDocument();
    expect(screen.queryByText('12s')).not.toBeInTheDocument();
  });
});

describe('QrScannedOverlay', () => {
  it('renders default and custom title/subtitle', () => {
    const { rerender } = render(<QrScannedOverlay />);
    expect(screen.getByText('QR Code Scanned!')).toBeInTheDocument();
    expect(screen.getByText('Authorizing Telegram session...')).toBeInTheDocument();

    rerender(<QrScannedOverlay title="Success" subtitle="Redirecting..." />);
    expect(screen.getByText('Success')).toBeInTheDocument();
    expect(screen.getByText('Redirecting...')).toBeInTheDocument();
  });
});

describe('TwoFactorStatusBanner', () => {
  it('renders fromQr and loading banners conditionally', () => {
    const { rerender } = render(<TwoFactorStatusBanner />);
    expect(screen.queryByText(/QR Code scanned successfully/i)).not.toBeInTheDocument();
    expect(screen.queryByText(/Verifying 2FA Password/i)).not.toBeInTheDocument();

    rerender(<TwoFactorStatusBanner fromQr loading />);
    expect(screen.getByText(/QR Code scanned successfully/i)).toBeInTheDocument();
    expect(screen.getByText(/Verifying 2FA Password/i)).toBeInTheDocument();
  });
});
