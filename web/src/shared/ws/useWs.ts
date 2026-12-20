// React Hook：登录后建立 WebSocket 连接，把事件分发给回调；返回当前连接状态。

import { useEffect, useRef, useState } from 'react';
import { useAuth } from '../auth/AuthContext';
import { buildWsUrl, WsClient, type WsStatus } from './wsClient';
import type { WsEvent } from '../api/types';

export function useWsEvents(onEvent: (event: WsEvent) => void): WsStatus {
  const { token } = useAuth();
  const [status, setStatus] = useState<WsStatus>('closed');
  const handlerRef = useRef(onEvent);
  handlerRef.current = onEvent;

  useEffect(() => {
    if (!token) {
      setStatus('closed');
      return;
    }
    const client = new WsClient({
      url: buildWsUrl(window.location, token),
      onEvent: (event) => handlerRef.current(event),
      onStatus: setStatus,
    });
    client.connect();
    return () => client.close();
  }, [token]);

  return status;
}
