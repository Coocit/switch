import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  ApiError,
  buildQuery,
  describeError,
  getStoredToken,
  request,
  setUnauthorizedHandler,
  storeToken,
  TOKEN_STORAGE_KEY,
} from './http';

function jsonResponse(body: unknown, status = 200, headers: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json', ...headers } });
}

afterEach(() => {
  vi.unstubAllGlobals();
  setUnauthorizedHandler(null);
});

describe('buildQuery', () => {
  it('跳过 null / undefined / 空串并做 URL 编码', () => {
    expect(buildQuery({ a: 1, b: '', c: null, d: undefined, e: 'x y', f: false })).toBe('?a=1&e=x+y&f=false');
    expect(buildQuery(undefined)).toBe('');
    expect(buildQuery({})).toBe('');
  });
});

describe('request', () => {
  it('携带 Bearer 令牌并返回统一信封中的 data', async () => {
    storeToken('jwt-1');
    const fetchMock = vi.fn(async () => jsonResponse({ code: 'OK', message: 'success', data: { x: 1 }, traceId: 't-1' }));
    vi.stubGlobal('fetch', fetchMock);
    const data = await request<{ x: number }>('GET', '/api/v1/x', { query: { a: 'b', skip: '' } });
    expect(data).toEqual({ x: 1 });
    const [url, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit];
    expect(url).toBe('/api/v1/x?a=b');
    expect(init.method).toBe('GET');
    expect((init.headers as Record<string, string>).Authorization).toBe('Bearer jwt-1');
    expect((init.headers as Record<string, string>).Accept).toBe('application/json');
  });

  it('skipAuth 不带令牌；POST 序列化 JSON 请求体', async () => {
    storeToken('jwt-1');
    const fetchMock = vi.fn(async () => jsonResponse({ code: 'OK', message: 'success', data: null, traceId: 't' }));
    vi.stubGlobal('fetch', fetchMock);
    await request('POST', '/api/v1/auth/login', { body: { username: 'admin' }, skipAuth: true });
    const [, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit];
    expect((init.headers as Record<string, string>).Authorization).toBeUndefined();
    expect((init.headers as Record<string, string>)['Content-Type']).toBe('application/json');
    expect(init.body).toBe('{"username":"admin"}');
  });

  it('错误信封转为 ApiError 并保留 code / traceId / Retry-After', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(async () => jsonResponse({ code: 'NOP-4001', message: '请求过于频繁', data: null, traceId: 'tr-429' }, 429, { 'Retry-After': '7' })),
    );
    await expect(request('GET', '/api/v1/x')).rejects.toMatchObject({
      name: 'ApiError',
      code: 'NOP-4001',
      status: 429,
      traceId: 'tr-429',
      retryAfterSec: 7,
      message: '请求过于频繁',
    });
  });

  it('401 触发未授权回调，skipAuth 请求不触发', async () => {
    const handler = vi.fn();
    setUnauthorizedHandler(handler);
    vi.stubGlobal('fetch', vi.fn(async () => jsonResponse({ code: 'NOP-2001', message: '未登录', data: null, traceId: 'tr' }, 401)));
    await expect(request('GET', '/api/v1/x')).rejects.toBeInstanceOf(ApiError);
    expect(handler).toHaveBeenCalledTimes(1);
    await expect(request('POST', '/api/v1/auth/login', { skipAuth: true, body: {} })).rejects.toBeInstanceOf(ApiError);
    expect(handler).toHaveBeenCalledTimes(1);
  });

  it('非 JSON 错误响应使用 HTTP 状态对应的默认文案', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response('<html>bad gateway</html>', { status: 500 })));
    await expect(request('GET', '/api/v1/x')).rejects.toMatchObject({
      code: 'HTTP-500',
      status: 500,
      message: '服务内部错误，请联系管理员',
      traceId: null,
    });
  });

  it('200 但业务码非 OK 也视为失败', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => jsonResponse({ code: 'NOP-1001', message: '字段校验失败', data: null, traceId: 't-biz' })));
    await expect(request('GET', '/api/v1/x')).rejects.toMatchObject({ code: 'NOP-1001', status: 200, traceId: 't-biz' });
  });

  it('网络异常转为 NOP-NETWORK', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => {
      throw new TypeError('Failed to fetch');
    }));
    await expect(request('GET', '/api/v1/x')).rejects.toMatchObject({ code: 'NOP-NETWORK', status: 0 });
  });

  it('令牌读写与 describeError', () => {
    storeToken('abc');
    expect(getStoredToken()).toBe('abc');
    expect(window.localStorage.getItem(TOKEN_STORAGE_KEY)).toBe('abc');
    storeToken(null);
    expect(getStoredToken()).toBeNull();
    expect(describeError(new ApiError('失败', { code: 'NOP-1', status: 400, traceId: 't' }))).toEqual({ message: '失败', traceId: 't', code: 'NOP-1' });
    expect(describeError(new Error('普通错误'))).toEqual({ message: '普通错误', traceId: null, code: null });
    expect(describeError('x')).toEqual({ message: '未知错误', traceId: null, code: null });
  });
});
