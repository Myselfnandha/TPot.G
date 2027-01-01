import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { RichMessageText } from '@/components/chat/RichMessageText';

const clipboardMock = vi.hoisted(() => ({
  safeCopyToClipboard: vi.fn(),
}));

vi.mock('@/lib/clipboard', () => ({
  safeCopyToClipboard: clipboardMock.safeCopyToClipboard,
}));

describe('RichMessageText', () => {
  beforeEach(() => {
    clipboardMock.safeCopyToClipboard.mockReset();
    clipboardMock.safeCopyToClipboard.mockResolvedValue(true);
  });

  it('renders formatted entities, reveals spoilers on click, and copies inline code', async () => {
    const text = 'bold secret code';
    render(
      <RichMessageText
        text={text}
        entities={[
          { type: 'bold', offset: 0, length: 4 },
          { type: 'spoiler', offset: 5, length: 6 },
          { type: 'code', offset: 12, length: 4 },
        ]}
      />,
    );

    expect(screen.getByText('bold').tagName).toBe('STRONG');

    const spoiler = screen.getByTitle('Click to reveal spoiler');
    fireEvent.click(spoiler);
    expect(screen.queryByTitle('Click to reveal spoiler')).not.toBeInTheDocument();
    expect(screen.getByText('secret')).toBeInTheDocument();

    const codeBtn = screen.getByTitle('Click to copy');
    fireEvent.click(codeBtn);
    await waitFor(() => {
      expect(clipboardMock.safeCopyToClipboard).toHaveBeenCalledWith('code');
    });
  });

  it('handles code block copy button and collapsible blockquote', async () => {
    const text = 'const x = 1;';
    const { rerender } = render(
      <RichMessageText
        text={text}
        entities={[{ type: 'pre', offset: 0, length: text.length, language: 'ts' }]}
      />,
    );

    expect(screen.getByText('ts')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: /Copy/i }));
    await waitFor(() => {
      expect(clipboardMock.safeCopyToClipboard).toHaveBeenCalledWith('const x = 1;');
      expect(screen.getByText('Copied')).toBeInTheDocument();
    });

    const quote = 'A'.repeat(240);
    rerender(
      <RichMessageText
        text={quote}
        entities={[{ type: 'blockquote', offset: 0, length: quote.length, collapsed: true }]}
      />,
    );

    fireEvent.click(screen.getByRole('button', { name: /Expand quote/i }));
    expect(screen.getByRole('button', { name: /Collapse quote/i })).toBeInTheDocument();
  });

  it('handles hashtags, bot commands, mentions, and in-chat message links', () => {
    const onHashtagClick = vi.fn();
    const onBotCommandClick = vi.fn();
    const onOpenTargetChat = vi.fn();
    const onJumpToMessage = vi.fn();

    render(
      <RichMessageText
        text="#news /start @movies https://t.me/movies/42"
        currentChat={{ id: -1001, username: 'movies' }}
        onHashtagClick={onHashtagClick}
        onBotCommandClick={onBotCommandClick}
        onOpenTargetChat={onOpenTargetChat}
        onJumpToMessage={onJumpToMessage}
      />,
    );

    fireEvent.click(screen.getByRole('button', { name: '#news' }));
    expect(onHashtagClick).toHaveBeenCalledWith('#news');

    fireEvent.click(screen.getByRole('button', { name: '/start' }));
    expect(onBotCommandClick).toHaveBeenCalledWith('/start');

    fireEvent.click(screen.getByRole('link', { name: '@movies' }));
    expect(onOpenTargetChat).toHaveBeenCalled();

    fireEvent.click(screen.getByRole('link', { name: 'https://t.me/movies/42' }));
    expect(onJumpToMessage).toHaveBeenCalledWith(42);
  });
});
