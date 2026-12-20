import { describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import type { AuthContextValue } from '../../shared/auth/AuthContext';
import { ApiError } from '../../shared/api/http';

const auth = vi.hoisted(() => ({ current: null as unknown as AuthContextValue }));

vi.mock('../../shared/auth/AuthContext', () => ({
  useAuth: () => auth.current,
}));

import { LoginPage } from './LoginPage';

function renderLogin(login: AuthContextValue['login'], from?: string) {
  auth.current = {
    status: 'anonymous',
    user: null,
    token: null,
    login,
    logout: vi.fn(),
    hasPermission: () => false,
  };
  return render(
    <MemoryRouter initialEntries={[{ pathname: '/login', state: from ? { from } : null }]}>
      <Routes>
        <Route path="/login" element={<LoginPage />} />
        <Route path="/topology" element={<div>拓扑首页</div>} />
        <Route path="/devices" element={<div>设备列表页</div>} />
      </Routes>
    </MemoryRouter>,
  );
}

describe('LoginPage', () => {
  it('未填写用户名与密码时显示校验提示且不调用登录', async () => {
    const login = vi.fn();
    renderLogin(login);
    fireEvent.click(screen.getByRole('button', { name: /登\s*录/ }));
    expect(await screen.findByText('请输入用户名')).toBeInTheDocument();
    expect(await screen.findByText('请输入密码')).toBeInTheDocument();
    expect(login).not.toHaveBeenCalled();
  });

  it('登录成功后跳转到来源页面', async () => {
    const login = vi.fn().mockResolvedValue({});
    renderLogin(login, '/devices?keyword=core');
    fireEvent.change(screen.getByLabelText('用户名'), { target: { value: '  admin ' } });
    fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'Passw0rd!' } });
    fireEvent.click(screen.getByRole('button', { name: /登\s*录/ }));
    await waitFor(() => expect(login).toHaveBeenCalledWith('admin', 'Passw0rd!'));
    expect(await screen.findByText('设备列表页')).toBeInTheDocument();
  });

  it('登录失败时展示错误说明与追踪号', async () => {
    const login = vi.fn().mockRejectedValue(new ApiError('用户名或密码错误', { code: 'NOP-40101', status: 401, traceId: 'trace-xyz' }));
    renderLogin(login);
    fireEvent.change(screen.getByLabelText('用户名'), { target: { value: 'admin' } });
    fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'wrong' } });
    fireEvent.click(screen.getByRole('button', { name: /登\s*录/ }));
    expect(await screen.findByText('用户名或密码错误')).toBeInTheDocument();
    expect(screen.getByText('追踪号：trace-xyz')).toBeInTheDocument();
    expect(screen.queryByText('拓扑首页')).toBeNull();
  });
});
