import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiRequestError, api, toContextualError } from '@/services/api';

function jsonResponse(body: unknown, init: ResponseInit = {}) {
  return new Response(JSON.stringify(body), {
    status: init.status ?? 200,
    headers: { 'Content-Type': 'application/json', ...(init.headers || {}) },
  });
}

describe('api service', () => {
  const fetchMock = vi.fn();

  beforeEach(() => {
    localStorage.clear();
    sessionStorage.clear();
    fetchMock.mockReset();
    vi.stubGlobal('fetch', fetchMock);
  });

  afterEach(() => {
    api.setStoredToken('');
    vi.unstubAllGlobals();
  });

  describe('token storage & listeners', () => {
    it('stores token in sessionStorage, clears localStorage, and notifies onTokenChange', () => {
      const listener = vi.fn();
      const unsub = api.onTokenChange(listener);

      api.setStoredToken('  my_secret_token  ');
      expect(api.getStoredToken()).toBe('my_secret_token');
      expect(sessionStorage.getItem('tg_api_auth_token')).toBe('my_secret_token');
      expect(localStorage.getItem('tg_api_auth_token')).toBeNull();
      expect(listener).toHaveBeenCalledWith('my_secret_token');

      api.setStoredToken('my_secret_token'); // unchanged -> no duplicate notification
      expect(listener).toHaveBeenCalledTimes(1);

      api.setStoredToken('');
      expect(api.getStoredToken()).toBe('');
      expect(listener).toHaveBeenCalledWith('');
      unsub();
    });
  });

  describe('request headers & error handling', () => {
    it('attaches Bearer and X-API-Key headers when token is present', async () => {
      api.setStoredToken('tok_123');
      fetchMock.mockResolvedValueOnce(jsonResponse({ authenticated: true }));

      await api.getAuthStatus();
      expect(fetchMock).toHaveBeenCalledWith(
        '/api/auth/status',
        expect.objectContaining({
          credentials: 'include',
          headers: expect.objectContaining({
            Accept: 'application/json',
            Authorization: 'Bearer tok_123',
            'X-API-Key': 'tok_123',
          }),
        })
      );
    });

    it('emits onAuthRequired on 401 except for device auth and v3 endpoints', async () => {
      const onAuth = vi.fn();
      const unsub = api.onAuthRequired(onAuth);

      fetchMock.mockResolvedValueOnce(jsonResponse({ detail: 'Unauthorized' }, { status: 401 }));
      await expect(api.getSettings()).rejects.toBeInstanceOf(ApiRequestError);
      expect(onAuth).toHaveBeenCalledTimes(1);

      fetchMock.mockResolvedValueOnce(jsonResponse({ detail: 'Bad code' }, { status: 401 }));
      await expect(api.getDeviceAuthStatus()).rejects.toBeInstanceOf(ApiRequestError);
      expect(onAuth).toHaveBeenCalledTimes(1);

      fetchMock.mockResolvedValueOnce(jsonResponse({ detail: 'Denied' }, { status: 401 }));
      await expect(api.v3IssueGrant(-1001, 5)).rejects.toBeInstanceOf(ApiRequestError);
      expect(onAuth).toHaveBeenCalledTimes(1);

      unsub();
    });

    it('parses validation detail arrays and Retry-After headers', async () => {
      fetchMock.mockResolvedValueOnce(
        jsonResponse(
          { detail: [{ loc: ['body', 'text'], msg: 'field required' }] },
          { status: 422, headers: { 'Retry-After': '12' } }
        )
      );

      let caught: ApiRequestError | null = null;
      try {
        await api.sendChatMessage(-1001, '');
      } catch (e) {
        caught = e as ApiRequestError;
      }

      expect(caught).toBeInstanceOf(ApiRequestError);
      expect(caught?.status).toBe(422);
      expect(caught?.detail).toBe('text: field required');
      expect(caught?.retryAfter).toBe(12);
    });

    it('wraps network failures in ApiRequestError(status=0) and preserves AbortError', async () => {
      fetchMock.mockRejectedValueOnce(new TypeError('Failed to fetch'));
      await expect(api.getAuthStatus()).rejects.toMatchObject({
        name: 'ApiRequestError',
        status: 0,
      });

      const abortErr = new DOMException('Aborted', 'AbortError');
      fetchMock.mockRejectedValueOnce(abortErr);
      await expect(api.getAuthStatus()).rejects.toBe(abortErr);
    });
  });

  describe('toContextualError', () => {
    it('formats ApiRequestError and generic errors', () => {
      const apiErr = new ApiRequestError('Boom', {
        status: 500,
        method: 'GET',
        endpoint: '/api/test',
        detail: 'Server boom',
      });
      expect(toContextualError(apiErr, 'Loading')).toMatchObject({
        title: 'Request Failed (500)',
        message: 'Server boom',
        context: 'Loading',
        endpoint: 'GET /api/test',
      });

      expect(toContextualError(new Error('Oops'), 'Saving')).toMatchObject({
        title: 'Operation Failed',
        message: 'Oops',
        context: 'Saving',
      });
    });
  });

  describe('endpoint builders & normalizers', () => {
    it('builds getChatMessages query params and normalizes getCinemaVideos', async () => {
      fetchMock.mockResolvedValueOnce(jsonResponse({ messages: [], chat_id: '-1001' }));
      await api.getChatMessages('-1001', 20, 100, ' hello ', 'video', {
        minId: 10,
        direction: 'forward',
        fetchAll: true,
      }, 7);

      const calledUrl = String(fetchMock.mock.calls[0][0]);
      expect(calledUrl).toContain('/api/chats/-1001/messages?');
      expect(calledUrl).toContain('limit=20');
      expect(calledUrl).toContain('offset_id=100');
      expect(calledUrl).toContain('search=hello');
      expect(calledUrl).toContain('media_filter=video');
      expect(calledUrl).toContain('min_id=10');
      expect(calledUrl).toContain('direction=forward');
      expect(calledUrl).toContain('fetch_all=true');
      expect(calledUrl).toContain('topic_id=7');

      fetchMock.mockResolvedValueOnce(
        jsonResponse({
          videos: [{ chat_id: '-1001', message_id: 1, file_size: 2048, width: 1920, height: 1080 }],
        })
      );
      const cinema = await api.getCinemaVideos('-1001', true);
      expect(cinema.videos[0]).toMatchObject({
        size: 2048,
        file_size: 2048,
        resolution: '1080p',
      });
    });

    it('buildMediaAccessUrl attaches v3 grant or rewrites mobile playback url', async () => {
      fetchMock.mockResolvedValueOnce(jsonResponse({ token: 'grant_xyz' }));
      const v3Url = await api.buildMediaAccessUrl('stream', -1001, 9, 'vid.mp4', true);
      expect(v3Url).toContain('/stream/-1001/9/vid.mp4?grant=grant_xyz');

      fetchMock.mockResolvedValueOnce(
        jsonResponse({ stream_url: 'http://localhost:8000/dl/-1001/9/vid.mp4?t=1' })
      );
      const streamUrl = await api.buildMediaAccessUrl('stream', -1001, 9, 'vid.mp4', false);
      expect(streamUrl).toBe('http://localhost:8000/stream/-1001/9/vid.mp4?t=1');

      fetchMock.mockRejectedValueOnce(new Error('offline'));
      const fallbackUrl = await api.buildMediaAccessUrl('dl', -1001, 9, 'vid.mp4', false);
      expect(fallbackUrl).toContain('/dl/-1001/9/vid.mp4');
    });
  });
});
