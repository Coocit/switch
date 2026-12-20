// 请求层：统一附加 Bearer 令牌、解析统一响应信封 { code, message, data, traceId }，
// 并把 HTTP 状态码 / 业务错误码 / 网络错误统一为 ApiError（携带 traceId 便于排障，见 08 交互规范 2）。

import type { ApiResponse } from './types';

/** 浏览器本地保存 JWT 的键名（Bearer 模式，见 06 接口设计 1.1）。 */
export const TOKEN_STORAGE_KEY = 'netops.token';

/** 统一错误对象：message 可直接展示给用户，traceId 用于排障。 */
export class ApiError extends Error {
  readonly code: string;
  readonly status: number;
  readonly traceId: string | null;
  readonly retryAfterSec: number | null;

  constructor(message: string, opts: { code: string; status: number; traceId?: string | null; retryAfterSec?: number | null }) {
    super(message);
    this.name = 'ApiError';
    this.code = opts.code;
    this.status = opts.status;
    this.traceId = opts.traceId ?? null;
    this.retryAfterSec = opts.retryAfterSec ?? null;
  }

  get isUnauthorized(): boolean {
    return this.status === 401;
  }
}

let unauthorizedHandler: (() => void) | null = null;

/** 注册 401 回调（由 AuthContext 注册：清除本地令牌并回到登录页）。 */
export function setUnauthorizedHandler(handler: (() => void) | null): void {
  unauthorizedHandler = handler;
}

export function getStoredToken(): string | null {
  try {
    return window.localStorage.getItem(TOKEN_STORAGE_KEY);
  } catch {
    return null;
  }
}

export function storeToken(token: string | null): void {
  try {
    if (token) {
      window.localStorage.setItem(TOKEN_STORAGE_KEY, token);
    } else {
      window.localStorage.removeItem(TOKEN_STORAGE_KEY);
    }
  } catch {
    // 本地存储不可用时忽略（仅影响刷新后的登录态保持）
  }
}

export type QueryValue = string | number | boolean | null | undefined;

/** 拼接查询串：跳过 null / undefined / 空字符串，并做 URL 编码。 */
export function buildQuery(params?: Record<string, QueryValue>): string {
  if (!params) {
    return '';
  }
  const search = new URLSearchParams();
  for (const [key, value] of Object.entries(params)) {
    if (value === null || value === undefined || value === '') {
      continue;
    }
    search.append(key, String(value));
  }
  const text = search.toString();
  return text ? `?${text}` : '';
}

function defaultMessage(status: number): string {
  switch (status) {
    case 400:
      return '请求参数有误';
    case 401:
      return '未登录或登录已过期，请重新登录';
    case 403:
      return '无权限执行该操作';
    case 404:
      return '请求的对象不存在';
    case 409:
      return '数据冲突，请刷新后重试';
    case 429:
      return '请求过于频繁，请稍后再试';
    case 500:
      return '服务内部错误，请联系管理员';
    default:
      return `请求失败（HTTP ${status}）`;
  }
}

export interface RequestOptions {
  query?: Record<string, QueryValue>;
  body?: unknown;
  signal?: AbortSignal;
  /** 登录接口等无需携带令牌的请求设为 true。 */
  skipAuth?: boolean;
}

/** 发起请求并返回统一信封中的 data；失败时抛出 ApiError。 */
export async function request<T>(method: string, path: string, options: RequestOptions = {}): Promise<T> {
  const headers: Record<string, string> = { Accept: 'application/json' };
  const token = options.skipAuth ? null : getStoredToken();
  if (token) {
    headers.Authorization = `Bearer ${token}`;
  }
  let body: string | undefined;
  if (options.body !== undefined) {
    headers['Content-Type'] = 'application/json';
    body = JSON.stringify(options.body);
  }

  let response: Response;
  try {
    response = await fetch(path + buildQuery(options.query), { method, headers, body, signal: options.signal });
  } catch (e) {
    if (e instanceof DOMException && e.name === 'AbortError') {
      throw e;
    }
    if (e instanceof Error && e.name === 'AbortError') {
      throw e;
    }
    throw new ApiError('网络不可达，请检查中心服务或网络连接', { code: 'NOP-NETWORK', status: 0 });
  }

  const text = await response.text();
  let payload: ApiResponse<T> | null = null;
  if (text) {
    try {
      payload = JSON.parse(text) as ApiResponse<T>;
    } catch {
      payload = null;
    }
  }

  if (!response.ok || !payload || payload.code !== 'OK') {
    const retryAfterHeader = response.headers.get('Retry-After');
    const retryAfterSec = retryAfterHeader !== null && retryAfterHeader !== '' && Number.isFinite(Number(retryAfterHeader))
      ? Number(retryAfterHeader)
      : null;
    const error = new ApiError(payload?.message || defaultMessage(response.status), {
      code: payload?.code ?? `HTTP-${response.status}`,
      status: response.status,
      traceId: payload?.traceId ?? response.headers.get('X-Trace-Id'),
      retryAfterSec,
    });
    if (response.status === 401 && !options.skipAuth) {
      unauthorizedHandler?.();
    }
    throw error;
  }
  return payload.data;
}

export const api = {
  get<T>(path: string, query?: Record<string, QueryValue>, signal?: AbortSignal): Promise<T> {
    return request<T>('GET', path, { query, signal });
  },
  post<T>(path: string, body?: unknown, query?: Record<string, QueryValue>): Promise<T> {
    return request<T>('POST', path, { body: body === undefined ? undefined : body, query });
  },
  put<T>(path: string, body?: unknown): Promise<T> {
    return request<T>('PUT', path, { body });
  },
  del<T>(path: string, query?: Record<string, QueryValue>): Promise<T> {
    return request<T>('DELETE', path, { query });
  },
};

/** 把任意异常转成可展示的文案（ApiError 带 traceId 后缀）。 */
export function describeError(error: unknown): { message: string; traceId: string | null; code: string | null } {
  if (error instanceof ApiError) {
    return { message: error.message, traceId: error.traceId, code: error.code };
  }
  if (error instanceof Error) {
    return { message: error.message, traceId: null, code: null };
  }
  return { message: '未知错误', traceId: null, code: null };
}
