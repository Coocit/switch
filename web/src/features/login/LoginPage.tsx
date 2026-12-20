// 登录页：用户名 + 密码；失败时展示接口返回的错误说明与 traceId（08 交互规范 2）。

import { useState } from 'react';
import { Alert, Button, Form, Input } from 'antd';
import { LockOutlined, UserOutlined } from '@ant-design/icons';
import { Navigate, useLocation, useNavigate } from 'react-router-dom';
import { useAuth } from '../../shared/auth/AuthContext';
import { describeError } from '../../shared/api/http';
import { APP_VERSION } from '../../app/version';

interface LoginForm {
  username: string;
  password: string;
}

export function LoginPage() {
  const { status, login } = useAuth();
  const navigate = useNavigate();
  const location = useLocation();
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<{ message: string; traceId: string | null } | null>(null);

  if (status === 'authenticated') {
    return <Navigate to="/topology" replace />;
  }

  const from = (location.state as { from?: string } | null)?.from;
  const target = from && from.startsWith('/') && !from.startsWith('/login') ? from : '/topology';

  const onFinish = async (values: LoginForm) => {
    setSubmitting(true);
    setError(null);
    try {
      await login(values.username.trim(), values.password);
      navigate(target, { replace: true });
    } catch (e) {
      const info = describeError(e);
      setError({ message: info.message, traceId: info.traceId });
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div className="login-page">
      <div className="login-card">
        <h1 className="login-title">NetOps 网络监控平台</h1>
        <p className="login-subtitle">请使用平台账号登录（版本 {APP_VERSION}）</p>
        <Form<LoginForm> layout="vertical" onFinish={onFinish} requiredMark={false} autoComplete="off">
          <Form.Item name="username" label="用户名" rules={[{ required: true, message: '请输入用户名' }]}>
            <Input prefix={<UserOutlined />} placeholder="用户名" autoFocus aria-label="用户名" />
          </Form.Item>
          <Form.Item name="password" label="密码" rules={[{ required: true, message: '请输入密码' }]}>
            <Input.Password prefix={<LockOutlined />} placeholder="密码" aria-label="密码" />
          </Form.Item>
          {error && (
            <Form.Item>
              <Alert
                type="error"
                showIcon
                message={error.message}
                description={error.traceId ? `追踪号：${error.traceId}` : undefined}
              />
            </Form.Item>
          )}
          <Button type="primary" htmlType="submit" block loading={submitting}>
            登录
          </Button>
        </Form>
      </div>
    </div>
  );
}
