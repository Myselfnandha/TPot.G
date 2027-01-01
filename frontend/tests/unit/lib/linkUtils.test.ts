import { describe, expect, it } from 'vitest';
import {
  buildRichTextBlocks,
  buildTelegramMessageLink,
  classifyTelegramTarget,
  isSafeHref,
  matchesChatTarget,
  normalizeHref,
  splitTrailingPunctuation,
  tokenizeMessageText,
} from '@/lib/linkUtils';

describe('linkUtils', () => {
  describe('isSafeHref', () => {
    it('allows safe URL schemes', () => {
      expect(isSafeHref('https://example.com')).toBe(true);
      expect(isSafeHref('http://localhost:3000/test')).toBe(true);
      expect(isSafeHref('mailto:user@example.com')).toBe(true);
      expect(isSafeHref('tel:+1234567890')).toBe(true);
      expect(isSafeHref('tg://resolve?domain=telegram')).toBe(true);
    });

    it('rejects unsafe schemes, empty strings, and control chars', () => {
      expect(isSafeHref('')).toBe(false);
      expect(isSafeHref('   ')).toBe(false);
      expect(isSafeHref('javascript:alert(1)')).toBe(false);
      expect(isSafeHref('data:text/html,<script>alert(1)</script>')).toBe(false);
      expect(isSafeHref('vbscript:msgbox(1)')).toBe(false);
      expect(isSafeHref('https://example.com/\nfoo')).toBe(false);
      expect(isSafeHref('https://example.com/\u0000')).toBe(false);
    });
  });

  describe('normalizeHref', () => {
    it('returns null for empty, null, undefined, or unsafe values', () => {
      expect(normalizeHref()).toBeNull();
      expect(normalizeHref(null)).toBeNull();
      expect(normalizeHref('   ')).toBeNull();
      expect(normalizeHref('javascript:void(0)')).toBeNull();
      expect(normalizeHref('https://a.com\r\nb')).toBeNull();
    });

    it('preserves safe absolute URLs and prefixes known shorthand domains', () => {
      expect(normalizeHref('  https://example.com/a  ')).toBe('https://example.com/a');
      expect(normalizeHref('tg://join?invite=abc')).toBe('tg://join?invite=abc');
      expect(normalizeHref('t.me/somechannel/12')).toBe('https://t.me/somechannel/12');
      expect(normalizeHref('telegram.me/foo')).toBe('https://telegram.me/foo');
      expect(normalizeHref('telegram.dog/bar')).toBe('https://telegram.dog/bar');
      expect(normalizeHref('www.example.com/path')).toBe('https://www.example.com/path');
    });

    it('handles allowBareDomain option', () => {
      expect(normalizeHref('example.com/path')).toBeNull();
      expect(normalizeHref('example.com/path', { allowBareDomain: true })).toBe(
        'https://example.com/path'
      );
      expect(normalizeHref('sub.domain.co.uk:8080/a?b=1', { allowBareDomain: true })).toBe(
        'https://sub.domain.co.uk:8080/a?b=1'
      );
    });
  });

  describe('buildTelegramMessageLink', () => {
    it('builds public username link and private -100 channel link', () => {
      expect(buildTelegramMessageLink({ id: 1, username: 'mychan' }, 42)).toBe(
        'https://t.me/mychan/42'
      );
      expect(
        buildTelegramMessageLink({ id: '-1001234567890', canonical_peer_id: '-1001234567890' }, 7)
      ).toBe('https://t.me/c/1234567890/7');
    });

    it('returns null for invalid message id or non-channel peer without username', () => {
      expect(buildTelegramMessageLink({ id: 1, username: 'mychan' }, 0)).toBeNull();
      expect(buildTelegramMessageLink({ id: 1, username: 'mychan' }, -3)).toBeNull();
      expect(buildTelegramMessageLink({ id: '99999' }, 5)).toBeNull();
    });
  });

  describe('splitTrailingPunctuation', () => {
    it('strips sentence punctuation while keeping balanced parens/brackets', () => {
      expect(splitTrailingPunctuation('https://example.com/a.,!')).toEqual({
        cleanUrl: 'https://example.com/a',
        trailing: '.,!',
      });
      expect(splitTrailingPunctuation('https://en.wikipedia.org/wiki/Foo_(bar)')).toEqual({
        cleanUrl: 'https://en.wikipedia.org/wiki/Foo_(bar)',
        trailing: '',
      });
      expect(splitTrailingPunctuation('https://en.wikipedia.org/wiki/Foo_(bar)).')).toEqual({
        cleanUrl: 'https://en.wikipedia.org/wiki/Foo_(bar)',
        trailing: ').',
      });
      expect(splitTrailingPunctuation('https://example.com/a]')).toEqual({
        cleanUrl: 'https://example.com/a',
        trailing: ']',
      });
    });
  });

  describe('classifyTelegramTarget', () => {
    it('classifies @mentions', () => {
      expect(classifyTelegramTarget('@my_channel')).toEqual({
        kind: 'chat',
        query: '@my_channel',
        externalHref: 'https://t.me/my_channel',
        username: 'my_channel',
      });
    });

    it('classifies tg:// deep links', () => {
      expect(classifyTelegramTarget('tg://join?invite=xyz123')).toEqual({
        kind: 'chat',
        query: 'tg://join?invite=xyz123',
        externalHref: 'https://t.me/+xyz123',
      });
      expect(classifyTelegramTarget('tg://resolve?domain=@testchan&post=99')).toEqual({
        kind: 'chat',
        query: 'tg://resolve?domain=@testchan&post=99',
        externalHref: 'https://t.me/testchan/99',
        username: 'testchan',
        messageId: 99,
      });
      expect(classifyTelegramTarget('tg://openmessage?channel_id=12345&message_id=55')).toEqual({
        kind: 'chat',
        query: 'tg://openmessage?channel_id=12345&message_id=55',
        externalHref: 'tg://openmessage?channel_id=12345&message_id=55',
        internalChannelId: '12345',
        messageId: 55,
      });
    });

    it('classifies t.me invite, private /c/, public, /s/, and non-chat utility links', () => {
      expect(classifyTelegramTarget('https://t.me/+AbCdEf').kind).toBe('chat');
      expect(classifyTelegramTarget('https://t.me/joinchat/AbCdEf').kind).toBe('chat');
      expect(classifyTelegramTarget('https://t.me/c/987654/12')).toEqual({
        kind: 'chat',
        query: 'https://t.me/c/987654/12',
        externalHref: 'https://t.me/c/987654/12',
        internalChannelId: '987654',
        messageId: 12,
      });
      expect(classifyTelegramTarget('t.me/s/newschan/88')).toEqual({
        kind: 'chat',
        query: 'https://t.me/s/newschan/88',
        externalHref: 'https://t.me/s/newschan/88',
        username: 'newschan',
        messageId: 88,
      });
      expect(classifyTelegramTarget('https://t.me/addstickers/pack').kind).toBe('external');
      expect(classifyTelegramTarget('https://t.me/').kind).toBe('external');
      expect(classifyTelegramTarget('https://example.com/page').kind).toBe('external');
    });
  });

  describe('matchesChatTarget', () => {
    it('matches by username (case-insensitive) or normalized internal channel id', () => {
      expect(
        matchesChatTarget({ id: 1, username: 'TestChan' }, { kind: 'chat', query: '', externalHref: '', username: 'testchan' })
      ).toBe(true);
      expect(
        matchesChatTarget(
          { id: '-100555666', canonical_peer_id: '-100555666' },
          { kind: 'chat', query: '', externalHref: '', internalChannelId: '555666' }
        )
      ).toBe(true);
      expect(
        matchesChatTarget(undefined, { kind: 'chat', query: '', externalHref: '', username: 'a' })
      ).toBe(false);
      expect(
        matchesChatTarget({ id: '-100111', username: 'other' }, { kind: 'chat', query: '', externalHref: '', username: 'nope', internalChannelId: '222' })
      ).toBe(false);
    });
  });

  describe('buildRichTextBlocks & tokenizeMessageText', () => {
    it('returns empty array for empty text', () => {
      expect(buildRichTextBlocks('')).toEqual([]);
      expect(tokenizeMessageText('')).toEqual([]);
    });

    it('tokenizes plain text with markdown links, mentions, hashtags, bot commands, emails, and URLs', () => {
      const text =
        'Hi @alice #news $USD /start mail me@example.com or [Docs](https://example.com/d) and https://t.me/chan/3.';
      const tokens = tokenizeMessageText(text);

      expect(tokens.some((t) => t.type === 'mention' && t.text === '@alice')).toBe(true);
      expect(tokens.some((t) => t.type === 'hashtag' && t.text === '#news')).toBe(true);
      expect(tokens.some((t) => t.type === 'hashtag' && t.text === '$USD')).toBe(true);
      expect(tokens.some((t) => t.type === 'bot_command' && t.text === '/start')).toBe(true);
      expect(tokens.some((t) => t.type === 'link' && t.href === 'mailto:me@example.com')).toBe(true);
      expect(tokens.some((t) => t.type === 'link' && t.text === 'Docs' && t.href === 'https://example.com/d')).toBe(true);
      expect(tokens.some((t) => t.type === 'link' && t.href === 'https://t.me/chan/3' && t.target.kind === 'chat')).toBe(true);
      expect(tokens.some((t) => t.type === 'text' && t.text === '.')).toBe(true);
    });

    it('builds pre, blockquote, styled, text_url, text_mention, phone, and email blocks from entities', () => {
      const text = 'Bold code quote Click';
      const blocks = buildRichTextBlocks(text, [
        { type: 'bold', offset: 0, length: 4 },
        { type: 'pre', offset: 5, length: 4, language: 'ts' },
        { type: 'blockquote', offset: 10, length: 5, collapsed: true },
        { type: 'text_url', offset: 16, length: 5, url: 'example.com' },
      ]);

      expect(blocks[0]).toEqual({
        kind: 'inline',
        tokens: [
          { type: 'text', text: 'Bold', styles: { bold: true } },
          { type: 'text', text: ' ', styles: undefined },
        ],
      });
      expect(blocks.some((b) => b.kind === 'pre' && b.text === 'code' && b.language === 'ts')).toBe(true);
      expect(blocks.some((b) => b.kind === 'blockquote' && b.collapsed === true)).toBe(true);
      const clickBlock = blocks[blocks.length - 1];
      expect(clickBlock.kind).toBe('inline');
      if (clickBlock.kind === 'inline') {
        expect(clickBlock.tokens.find((t) => t.type === 'link')).toMatchObject({
          type: 'link',
          text: 'Click',
          href: 'https://example.com',
        });
      }

      const flat = tokenizeMessageText(text, [{ type: 'pre', offset: 5, length: 4 }]);
      expect(flat.some((t) => t.text === 'code' && t.styles?.code === true)).toBe(true);
    });

    it('drops unsafe text_url entities and preserves text', () => {
      const blocks = buildRichTextBlocks('bad', [
        { type: 'text_url', offset: 0, length: 3, url: 'javascript:alert(1)' },
      ]);
      expect(blocks).toEqual([
        { kind: 'inline', tokens: [{ type: 'text', text: 'bad', styles: undefined }] },
      ]);
    });

    it('handles text_mention, email, and phone entities', () => {
      const text = 'Bob a@b.co +1 (555) 123-4567';
      const tokens = tokenizeMessageText(text, [
        { type: 'text_mention', offset: 0, length: 3, user_id: 42 },
        { type: 'email', offset: 4, length: 6 },
        { type: 'phone', offset: 11, length: 17 },
      ]);

      expect(tokens.find((t) => t.type === 'text_mention')).toMatchObject({
        type: 'text_mention',
        text: 'Bob',
        userId: 42,
      });
      expect(tokens.find((t) => t.text === 'a@b.co')).toMatchObject({
        type: 'link',
        href: 'mailto:a@b.co',
      });
      expect(tokens.find((t) => t.text === '+1 (555) 123-4567')).toMatchObject({
        type: 'link',
        href: 'tel:+15551234567',
      });
    });
  });
});
