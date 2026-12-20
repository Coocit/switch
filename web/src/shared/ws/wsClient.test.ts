import { afterEach, describe, expect, it, vi } from 'vitest';
import { buildWsUrl, nextBackoffMs, parseWsMessage, WsClient, type SocketLike } from './wsClient';

class FakeSocket implements SocketLike {
  onopen: ((ev: Event) => void) | null = null;
  onmessage: ((ev: MessageEvent) => void) | null = null;
  onerror: ((ev: Event) => void) | null = null;
  onclose: ((ev: CloseEvent) => void) | null = null;
  closed = false;

  constructor(public readonly url: string) {}

  close(): void {
    this.closed = true;
  }

  open(): void {
    this.onopen?.(new Event('open'));
  }

  message(data: string): void {
    this.onmessage?.({ data } as MessageEvent);
  }

  drop(): void {
    this.onclose?.({} as CloseEvent);
  }
}

afterEach(() => {
  vi.useRealTimers();
});

describe('parseWsMessage', () => {
  it('解析合法事件并兜底缺省字段', () => {
    expect(
      parseWsMessage('{"topic":"device.status","siteId":"s1","at":123,"payload":{"deviceId":"d1","status":"offline"}}'),
    ).toEqual({ topic: 'device.status', siteId: 's1', at: 123, payload: { deviceId: 'd1', status: 'offline' } });
    expect(parseWsMessage('{"topic":"alarm.raised"}')).toEqual({ topic: 'alarm.raised', siteId: null, at: 0, payload: {} });
  });

  it('非法输入返回 null，不抛出异常', () => {
    expect(parseWsMessage('not json')).toBeNull();
    expect(parseWsMessage('{}')).toBeNull();
    expect(parseWsMessage('{"topic":""}')).toBeNull();
    expect(parseWsMessage('null')).toBeNull();
    expect(parseWsMessage('{"topic":"x","payload":[1,2]}')).toEqual({ topic: 'x', siteId: null, at: 0, payload: {} });
  });
});

describe('nextBackoffMs / buildWsUrl', () => {
  it('指数退避 1s 起步、上限 30s', () => {
    expect([0, 1, 2, 3, 4, 5, 10].map(nextBackoffMs)).toEqual([1000, 2000, 4000, 8000, 16000, 30000, 30000]);
  });

  it('https 使用 wss，令牌做 URL 编码', () => {
    expect(buildWsUrl({ protocol: 'https:', host: 'center.example' }, 'a b+c')).toBe('wss://center.example/ws?token=a%20b%2Bc');
    expect(buildWsUrl({ protocol: 'http:', host: '127.0.0.1:5173' }, 't')).toBe('ws://127.0.0.1:5173/ws?token=t');
  });
});

describe('WsClient', () => {
  it('连接、分发事件，断线后按退避重连，成功后重置退避', () => {
    vi.useFakeTimers();
    const sockets: FakeSocket[] = [];
    const events: string[] = [];
    const statuses: string[] = [];
    const client = new WsClient({
      url: 'ws://x/ws?token=t',
      onEvent: (e) => events.push(e.topic),
      onStatus: (s) => statuses.push(s),
      createSocket: (url) => {
        const socket = new FakeSocket(url);
        sockets.push(socket);
        return socket;
      },
    });
    client.connect();
    expect(sockets).toHaveLength(1);
    sockets[0].open();
    sockets[0].message('{"topic":"alarm.raised","payload":{"title":"x"}}');
    sockets[0].message('bad');
    expect(events).toEqual(['alarm.raised']);
    expect(statuses).toEqual(['connecting', 'open']);

    sockets[0].drop();
    expect(statuses[statuses.length - 1]).toBe('closed');
    vi.advanceTimersByTime(999);
    expect(sockets).toHaveLength(1);
    vi.advanceTimersByTime(1);
    expect(sockets).toHaveLength(2);

    sockets[1].open();
    sockets[1].drop();
    vi.advanceTimersByTime(1000);
    expect(sockets).toHaveLength(3);

    client.close();
    expect(sockets[2].closed).toBe(true);
    vi.advanceTimersByTime(60_000);
    expect(sockets).toHaveLength(3);
  });

  it('连续失败时退避时间递增', () => {
    vi.useFakeTimers();
    const sockets: FakeSocket[] = [];
    const client = new WsClient({
      url: 'ws://x/ws?token=t',
      onEvent: () => undefined,
      createSocket: (url) => {
        const socket = new FakeSocket(url);
        sockets.push(socket);
        return socket;
      },
    });
    client.connect();
    sockets[0].drop();
    vi.advanceTimersByTime(1000);
    expect(sockets).toHaveLength(2);
    sockets[1].drop();
    vi.advanceTimersByTime(1999);
    expect(sockets).toHaveLength(2);
    vi.advanceTimersByTime(1);
    expect(sockets).toHaveLength(3);
    client.close();
  });
});
