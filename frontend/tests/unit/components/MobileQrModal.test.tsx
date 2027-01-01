import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { MobileQrModal } from '@/components/MobileQrModal';

const apiMock = vi.hoisted(() => ({
  getMobilePlaybackInfo: vi.fn(),
}));

const clipboardMock = vi.hoisted(() => ({
  safeCopyToClipboard: vi.fn(),
}));

const appMock = vi.hoisted(() => ({
  addToast: vi.fn(),
}));

vi.mock('@/services/api', () => ({
  api: apiMock,
}));

vi.mock('@/lib/clipboard', () => ({
  safeCopyToClipboard: clipboardMock.safeCopyToClipboard,
}));

vi.mock('@/context/AppContext', () => ({
  useApp: () => appMock,
}));

const sampleVideo = {
  chat_id: -100123,
  message_id: 42,
  filename: 'movie.mp4',
};

const sampleMobileInfo = {
  host: '192.168.1.10:8088',
  lan_ip: '192.168.1.10',
  lan_stream_url: 'http://192.168.1.10:8088/stream/abc/42?token=xyz',
  lan_qrcode_data_url: 'data:image/png;base64,fakeqr',
  playback_token_expires_in_seconds: 7200,
};

describe('MobileQrModal', () => {
  beforeEach(() => {
    apiMock.getMobilePlaybackInfo.mockReset();
    clipboardMock.safeCopyToClipboard.mockReset();
    appMock.addToast.mockReset();
  });

  it('does not fetch when closed or video is null', () => {
    render(<MobileQrModal open={false} onOpenChange={vi.fn()} video={sampleVideo} />);
    expect(apiMock.getMobilePlaybackInfo).not.toHaveBeenCalled();

    render(<MobileQrModal open onOpenChange={vi.fn()} video={null} />);
    expect(apiMock.getMobilePlaybackInfo).not.toHaveBeenCalled();
  });

  it('loads and displays QR code, host info, expiration hours, and action links', async () => {
    apiMock.getMobilePlaybackInfo.mockResolvedValueOnce(sampleMobileInfo);

    render(<MobileQrModal open onOpenChange={vi.fn()} video={sampleVideo} />);

    expect(await screen.findByAltText('Stream QR Code')).toHaveAttribute(
      'src',
      sampleMobileInfo.lan_qrcode_data_url,
    );
    expect(apiMock.getMobilePlaybackInfo).toHaveBeenCalledWith(-100123, 42, 'movie.mp4');
    expect(screen.getByText(/expires after 2 hours/i)).toBeInTheDocument();
    expect(screen.getByText('Wi-Fi Host: 192.168.1.10:8088')).toBeInTheDocument();

    const vlcLink = screen.getByRole('link', { name: /Open stream in VLC for Android/i });
    expect(vlcLink).toHaveAttribute(
      'href',
      'intent://192.168.1.10:8088/stream/abc/42?token=xyz#Intent;scheme=http;package=org.videolan.vlc;end',
    );

    const openLink = screen.getByRole('link', { name: 'Open Stream' });
    expect(openLink).toHaveAttribute('href', sampleMobileInfo.lan_stream_url);
  });

  it('copies stream URL and handles clipboard success and failure', async () => {
    apiMock.getMobilePlaybackInfo.mockResolvedValueOnce(sampleMobileInfo);
    clipboardMock.safeCopyToClipboard.mockResolvedValueOnce(true);

    render(<MobileQrModal open onOpenChange={vi.fn()} video={sampleVideo} />);

    const copyBtn = await screen.findByRole('button', { name: /Copy URL/i });
    fireEvent.click(copyBtn);

    await waitFor(() => {
      expect(clipboardMock.safeCopyToClipboard).toHaveBeenCalledWith(sampleMobileInfo.lan_stream_url);
      expect(screen.getByText('Copied!')).toBeInTheDocument();
      expect(appMock.addToast).toHaveBeenCalledWith(
        expect.objectContaining({ type: 'success', title: 'Copied to Clipboard' }),
      );
    });

    clipboardMock.safeCopyToClipboard.mockResolvedValueOnce(false);
    fireEvent.click(screen.getByRole('button', { name: /Copied!/i }));

    await waitFor(() => {
      expect(appMock.addToast).toHaveBeenCalledWith(
        expect.objectContaining({ type: 'error', title: 'Copy Failed' }),
      );
    });
  });

  it('shows error banner on load failure and retries successfully', async () => {
    apiMock.getMobilePlaybackInfo
      .mockRejectedValueOnce(new Error('LAN unavailable'))
      .mockResolvedValueOnce(sampleMobileInfo);

    render(<MobileQrModal open onOpenChange={vi.fn()} video={sampleVideo} />);

    expect(await screen.findByText('LAN unavailable')).toBeInTheDocument();
    expect(appMock.addToast).toHaveBeenCalledWith(
      expect.objectContaining({ type: 'error', title: 'Network Hub Error', message: 'LAN unavailable' }),
    );

    fireEvent.click(screen.getByRole('button', { name: /Retry/i }));
    expect(await screen.findByAltText('Stream QR Code')).toBeInTheDocument();
    expect(apiMock.getMobilePlaybackInfo).toHaveBeenCalledTimes(2);
  });
});
