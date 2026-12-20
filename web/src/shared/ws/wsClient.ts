// WebSocket 客户端：连接 /ws?token=<jwt>，解析 { topic, siteId, at, payload } 事件，
// 断线后指数退避重连（1s、2s、4s… 上限 30s）。

import type { WsEvent } from '../api/types';

export type WsStatus = 'connecting' | 'open' | 'closed';

/** 解析一条 WebSocket 文本消息；格式不合法返回 null（不抛出）。 */
export function parseWsMessage(raw: string): WsEvent | null {
  try {
    const obj = JSON.parse(raw) as Partial<WsEvent> | null;
    if (!obj || typeof obj !== 'object' || typeof obj.topic !== 'string' || obj.topic.length === 0) {
      return null;
    }
    const payload = obj.payload && typeof obj.payload === 'object' && !Array.isArray(obj.payload)
      ? (obj.payload as Record<string, unknown>)
      : {};
    return {
      topic: obj.topic,
      siteId: typeof obj.siteId === 'string' ? obj.siteId : null,
      at: typeof obj.at === 'number' ? obj.at : 0,
      payload,
    };
  } catch {
    return null;
  }
}

/** 第 attempt 次重连的等待时间（毫秒）：1s 起步，每次翻倍，上限 30s。 */
export function nextBackoffMs(attempt: number): number {
  const n = Math.max(0, Math.min(Math.floor(attempt), 5));
  return Math.min(30_000, 1000 * 2 ** n);
}

/** 根据当前页面地址拼出 WebSocket 地址（https → wss）。 */
export function buildWsUrl(location: { protocol: string; host: string }, token: string): string {
  const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
  return `${proto}//${location.host}/ws?token=${encodeURIComponent(token)}`;
}

/** 最小 WebSocket 接口，便于测试注入假实现。 */
export interface SocketLike {
  onopen: ((ev: Event) => void) | null;
  onmessage: ((ev: MessageEvent) => void) | null;
  onerror: ((ev: Event) => void) | null;
  onclose: ((ev: CloseEvent) => void) | null;
  close(): void;
}

export interface WsClientOptions {
  url: string;
  onEvent: (event: WsEvent) => void;
  onStatus?: (status: WsStatus) => void;
  createSocket?: (url: string) => SocketLike;
}

export class WsClient {
  private socket: SocketLike | null = null;
  private timer: ReturnType<typeof setTimeout> | null = null;
  private attempt = 0;
  private closedByUser = false;

  constructor(private readonly options: WsClientOptions) {}

  connect(): void {
    this.closedByUser = false;
    this.open();
  }

  close(): void {
    this.closedByUser = true;
    if (this.timer !== null) {
      clearTimeout(this.timer);
      this.timer = null;
    }
    const socket = this.socket;
    this.socket = null;
    if (socket) {
      socket.onopen = null;
      socket.onmessage = null;
      socket.onerror = null;
      socket.onclose = null;
      socket.close();
    }
  }

  private open(): void {
    const factory = this.options.createSocket ?? ((url: string) => new WebSocket(url) as unknown as SocketLike);
    this.options.onStatus?.('connecting');
    let socket: SocketLike;
    try {
      socket = factory(this.options.url);
    } catch {
      this.scheduleReconnect();
      return;
    }
    this.socket = socket;
    socket.onopen = () => {
      this.attempt = 0;
      this.options.onStatus?.('open');
    };
    socket.onmessage = (ev: MessageEvent) => {
      const event = parseWsMessage(String(ev.data));
      if (event) {
        this.options.onEvent(event);
      }
    };
    socket.onerror = () => {
      // 错误之后浏览器会触发 onclose，由 onclose 统一重连
    };
    socket.onclose = () => {
      if (this.socket === socket) {
        this.socket = null;
      }
      this.options.onStatus?.('closed');
      if (!this.closedByUser) {
        this.scheduleReconnect();
      }
    };
  }

  private scheduleReconnect(): void {
    const delay = nextBackoffMs(this.attempt);
    this.attempt += 1;
    this.timer = setTimeout(() => {
      this.timer = null;
      if (!this.closedByUser) {
        this.open();
      }
    }, delay);
  }
}
