// 登录态：JWT 存 localStorage，启动时调用 /api/v1/auth/me 校验；401 时自动清除并回到未登录态。

import { createContext, useCallback, useContext, useEffect, useMemo, useState, type ReactNode } from 'react';
import { request, setUnauthorizedHandler, storeToken, getStoredToken } from '../api/http';
import type { LoginResponse, UserView } from '../api/types';

export type AuthStatus = 'loading' | 'authenticated' | 'anonymous';

export interface AuthContextValue {
  status: AuthStatus;
  user: UserView | null;
  token: string | null;
  login: (username: string, password: string) => Promise<UserView>;
  logout: () => Promise<void>;
  hasPermission: (permission: string) => boolean;
}

const AuthContext = createContext<AuthContextValue | null>(null);

/** 纯函数：判断用户是否具备某权限点。 */
export function hasPermission(user: UserView | null, permission: string): boolean {
  return !!user && Array.isArray(user.permissions) && user.permissions.includes(permission);
}

export function AuthProvider({ children }: { children: ReactNode }) {
  const [status, setStatus] = useState<AuthStatus>(() => (getStoredToken() ? 'loading' : 'anonymous'));
  const [user, setUser] = useState<UserView | null>(null);
  const [token, setToken] = useState<string | null>(() => getStoredToken());

  const clearSession = useCallback(() => {
    storeToken(null);
    setToken(null);
    setUser(null);
    setStatus('anonymous');
  }, []);

  useEffect(() => {
    setUnauthorizedHandler(() => {
      clearSession();
    });
    return () => setUnauthorizedHandler(null);
  }, [clearSession]);

  useEffect(() => {
    let cancelled = false;
    const existing = getStoredToken();
    if (!existing) {
      return;
    }
    request<UserView>('GET', '/api/v1/auth/me')
      .then((me) => {
        if (cancelled) {
          return;
        }
        setUser(me);
        setToken(existing);
        setStatus('authenticated');
      })
      .catch(() => {
        if (cancelled) {
          return;
        }
        clearSession();
      });
    return () => {
      cancelled = true;
    };
  }, [clearSession]);

  const login = useCallback(async (username: string, password: string): Promise<UserView> => {
    const result = await request<LoginResponse>('POST', '/api/v1/auth/login', {
      body: { username, password },
      skipAuth: true,
    });
    storeToken(result.token);
    setToken(result.token);
    setUser(result.user);
    setStatus('authenticated');
    return result.user;
  }, []);

  const logout = useCallback(async (): Promise<void> => {
    try {
      await request<void>('POST', '/api/v1/auth/logout');
    } catch {
      // 退出接口失败也清除本地会话
    }
    clearSession();
  }, [clearSession]);

  const value = useMemo<AuthContextValue>(
    () => ({
      status,
      user,
      token,
      login,
      logout,
      hasPermission: (permission: string) => hasPermission(user, permission),
    }),
    [status, user, token, login, logout],
  );

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

export function useAuth(): AuthContextValue {
  const ctx = useContext(AuthContext);
  if (!ctx) {
    throw new Error('useAuth 必须在 AuthProvider 内使用');
  }
  return ctx;
}
