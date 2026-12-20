import { describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen } from '@testing-library/react';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import type { AuthContextValue } from '../shared/auth/AuthContext';

const auth = vi.hoisted(() => ({ current: null as unknown as AuthContextValue }));

vi.mock('../shared/auth/AuthContext', () => ({
  useAuth: () => auth.current,
}));

import { NotFoundPage, PlaceholderPage, RequireAuth, RequirePermission } from './guards';

function setAuth(partial: Partial<AuthContextValue>) {
  auth.current = {
    status: 'authenticated',
    user: null,
    token: 't',
    login: vi.fn(),
    logout: vi.fn(),
    hasPermission: () => false,
    ...partial,
  };
}

describe('路由守卫', () => {
  it('RequireAuth：校验中显示加载提示', () => {
    setAuth({ status: 'loading' });
    render(
      <MemoryRouter>
        <RequireAuth>
          <div>受保护内容</div>
        </RequireAuth>
      </MemoryRouter>,
    );
    expect(screen.getByText('正在校验登录状态…')).toBeInTheDocument();
    expect(screen.queryByText('受保护内容')).toBeNull();
  });

  it('RequireAuth：未登录时跳转登录页并记录来源', () => {
    setAuth({ status: 'anonymous' });
    render(
      <MemoryRouter initialEntries={['/devices?keyword=core']}>
        <Routes>
          <Route
            path="/devices"
            element={
              <RequireAuth>
                <div>受保护内容</div>
              </RequireAuth>
            }
          />
          <Route path="/login" element={<div>登录页</div>} />
        </Routes>
      </MemoryRouter>,
    );
    expect(screen.getByText('登录页')).toBeInTheDocument();
  });

  it('RequireAuth：已登录时渲染子节点', () => {
    setAuth({ status: 'authenticated' });
    render(
      <MemoryRouter>
        <RequireAuth>
          <div>受保护内容</div>
        </RequireAuth>
      </MemoryRouter>,
    );
    expect(screen.getByText('受保护内容')).toBeInTheDocument();
  });

  it('RequirePermission：缺少权限时显示 403 及所需权限说明', () => {
    setAuth({ hasPermission: () => false });
    render(
      <MemoryRouter initialEntries={['/settings/tokens']}>
        <Routes>
          <Route
            path="/settings/tokens"
            element={
              <RequirePermission permission="token:manage">
                <div>令牌管理</div>
              </RequirePermission>
            }
          />
          <Route path="/topology" element={<div>拓扑页</div>} />
        </Routes>
      </MemoryRouter>,
    );
    expect(screen.getByText('403 无权限访问')).toBeInTheDocument();
    expect(screen.getByText(/当前账号缺少所需权限：/)).toBeInTheDocument();
    expect(screen.queryByText('令牌管理')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: '返回首页' }));
    expect(screen.getByText('拓扑页')).toBeInTheDocument();
  });

  it('RequirePermission：具备权限时渲染子节点', () => {
    setAuth({ hasPermission: (p) => p === 'token:manage' });
    render(
      <MemoryRouter>
        <RequirePermission permission="token:manage">
          <div>令牌管理</div>
        </RequirePermission>
      </MemoryRouter>,
    );
    expect(screen.getByText('令牌管理')).toBeInTheDocument();
  });

  it('404 与占位页文案', () => {
    setAuth({});
    render(
      <MemoryRouter>
        <NotFoundPage />
      </MemoryRouter>,
    );
    expect(screen.getByText('404 页面不存在')).toBeInTheDocument();
  });

  it('PlaceholderPage 标注里程碑', () => {
    render(
      <MemoryRouter>
        <PlaceholderPage title="报表中心" milestone="M1" />
      </MemoryRouter>,
    );
    expect(screen.getByText('报表中心（M1 提供）')).toBeInTheDocument();
  });
});
