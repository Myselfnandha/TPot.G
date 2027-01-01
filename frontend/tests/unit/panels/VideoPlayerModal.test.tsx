import { fireEvent, render, screen } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { CinemaVideo } from '@/types';

const apiMock = vi.hoisted(() => ({
  getStoredToken: vi.fn(() => ''),
  probeMediaStreams: vi.fn().mockResolvedValue({ audio_tracks: [], subtitle_tracks: [] }),
  updatePlaybackProgress: vi.fn().mockResolvedValue({}),
  removeContinueWatching: vi.fn().mockResolvedValue({}),
  launchVlc: vi.fn().mockResolvedValue({}),
  triggerFdm: vi.fn().mockResolvedValue({}),
  v3IssueGrant: vi.fn().mockResolvedValue({ grant_token: 'grant-1' }),
}));

vi.mock('@/services/api', () => ({
  api: apiMock,
}));

vi.mock('@/services/prewarm', () => ({
  schedulePrewarm: vi.fn(),
  setPrewarmSuspended: vi.fn(),
}));

import { VideoPlayerModal } from '@/components/VideoPlayerModal';

const sampleVideo: CinemaVideo & { playback_seconds?: number } = {
  chat_id: -10042,
  message_id: 99,
  filename: 'Sample.Movie.2025.1080p.mp4',
  size_bytes: 1024 * 1024 * 500,
  duration: 120,
  width: 1920,
  height: 1080,
  mime_type: 'video/mp4',
  date: 1700000000,
};

describe('VideoPlayerModal', () => {
  beforeEach(() => {
    vi.spyOn(HTMLMediaElement.prototype, 'play').mockResolvedValue(undefined);
    vi.spyOn(HTMLMediaElement.prototype, 'pause').mockImplementation(() => {});
  });

  it('renders nothing when video is null', () => {
    const { container } = render(
      <VideoPlayerModal video={null} open={true} onOpenChange={vi.fn()} />,
    );
    expect(container).toBeEmptyDOMElement();
  });

  it('renders closed dialog without active video session when open is false', () => {
    render(
      <VideoPlayerModal video={sampleVideo} open={false} onOpenChange={vi.fn()} />,
    );
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  });

  it('renders open dialog with video element and triggers onOpenChange(false) on close', () => {
    const onOpenChange = vi.fn();
    render(
      <VideoPlayerModal video={sampleVideo} open={true} onOpenChange={onOpenChange} />,
    );

    const dialog = screen.getByRole('dialog');
    expect(dialog).toBeInTheDocument();
    expect(dialog.querySelector('video')).toBeInTheDocument();

    const closeBtn = screen.getByRole('button', { name: /Close/i });
    fireEvent.click(closeBtn);
    expect(onOpenChange).toHaveBeenCalledWith(false);
  });
});
