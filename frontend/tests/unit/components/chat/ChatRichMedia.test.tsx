import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import type { ChatMessage } from '@/types';
import { ChatRichMedia } from '@/components/chat/ChatRichMedia';

function makeHandlers() {
  return {
    onPlayVideo: vi.fn(),
    onPlayVlc: vi.fn(),
    onOpenPhoto: vi.fn(),
    onDownloadMedia: vi.fn(),
    onTriggerFdm: vi.fn(),
    onVotePoll: vi.fn(),
    onClickInlineButton: vi.fn(),
  };
}

function makeBaseMsg(overrides: Partial<ChatMessage>): ChatMessage {
  return {
    id: 10,
    date: '2026-01-01T00:00:00Z',
    text: '',
    out: false,
    ...overrides,
  };
}

describe('ChatRichMedia', () => {
  it('renders video media and triggers Play, VLC, FDM, and Download actions', () => {
    const handlers = makeHandlers();
    const msg = makeBaseMsg({
      media: {
        type: 'video',
        file_name: 'My.Video.2026.mkv',
        file_size: 1048576,
        duration: 95,
      },
    });

    render(
      <ChatRichMedia
        chatId={-1001}
        msg={msg}
        dlUrl="/dl/10"
        {...handlers}
      />,
    );

    expect(screen.getByText('1:35')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: 'Play' }));
    expect(handlers.onPlayVideo).toHaveBeenCalledWith(msg);

    fireEvent.click(screen.getByRole('button', { name: 'VLC' }));
    expect(handlers.onPlayVlc).toHaveBeenCalledWith(msg);

    fireEvent.click(screen.getByRole('button', { name: 'FDM' }));
    expect(handlers.onTriggerFdm).toHaveBeenCalledWith(msg);

    const dlLink = screen.getByTitle('Download video');
    expect(dlLink).toHaveAttribute('href', '/dl/10');
    fireEvent.click(dlLink);
    expect(handlers.onDownloadMedia).toHaveBeenCalled();
  });

  it('renders poll media, computes percentages, and handles voting', () => {
    const handlers = makeHandlers();
    const msg = makeBaseMsg({
      media: {
        type: 'poll',
        question: 'Favorite format?',
        total_voters: 4,
        options: [
          { id: '0', text: 'MKV', voters: 3, chosen: true },
          { id: '1', text: 'MP4', voters: 1, chosen: false },
        ],
      },
    });

    render(
      <ChatRichMedia
        chatId={-1001}
        msg={msg}
        dlUrl="/dl/10"
        {...handlers}
      />,
    );

    expect(screen.getByText('Favorite format?')).toBeInTheDocument();
    expect(screen.getByText('75%')).toBeInTheDocument();
    expect(screen.getByText('25%')).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: /MP4/i }));
    expect(handlers.onVotePoll).toHaveBeenCalledWith(msg, '1');
  });

  it('renders photo, document, webpage, and inline callback/link buttons', () => {
    const handlers = makeHandlers();
    const photoMsg = makeBaseMsg({
      media: { type: 'photo', file_name: 'pic.jpg', thumb_url: '/thumb/pic.jpg' },
    });

    const { rerender } = render(
      <ChatRichMedia chatId={-1001} msg={photoMsg} dlUrl="/dl/10" {...handlers} />,
    );
    fireEvent.click(screen.getByAltText('pic.jpg'));
    expect(handlers.onOpenPhoto).toHaveBeenCalledWith(photoMsg);

    const docMsg = makeBaseMsg({
      media: { type: 'document', file_name: 'archive.zip', file_size: 2048 },
      buttons: [
        [
          { text: 'Callback Btn', row: 0, col: 0, has_callback: true },
          { text: 'Docs', row: 0, col: 1, url: 'https://example.com' },
        ],
      ],
    });
    rerender(
      <ChatRichMedia chatId={-1001} msg={docMsg} dlUrl="/dl/10" {...handlers} />,
    );

    expect(screen.getByText('archive.zip')).toBeInTheDocument();
    fireEvent.click(screen.getByTitle('Download with FDM'));
    expect(handlers.onTriggerFdm).toHaveBeenCalledWith(docMsg);

    fireEvent.click(screen.getByRole('button', { name: 'Callback Btn' }));
    expect(handlers.onClickInlineButton).toHaveBeenCalledWith(docMsg, 0, 0, undefined);

    const docsLink = screen.getByRole('link', { name: 'Docs' });
    expect(docsLink).toHaveAttribute('href', 'https://example.com');
  });
});
