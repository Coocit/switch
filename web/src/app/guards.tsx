// 路由守卫与通用结果页：登录守卫、权限守卫、403、404、占位页。

import type { ReactNode } from 'react';
import { Button, Result, Spin } from 'antd';
import { Navigate, useLocation, useNavigate } from 'react-router-dom';
import { useAuth } from '../shared/auth/AuthContext';
import { permissionLabel } from '../shared/utils/status';

export function RequireAuth({ children }: { children: ReactNode }) {
  const { status } = useAuth();
  const location = useLocation();
  if (status === 'loading') {
    return (
      <div className="page-center">
        <Spin size="large" />
        <span>正在校验登录状态…</span>
      </div>
    );
  }
  if (status === 'anonymous') {
    return <Navigate to="/login" replace state={{ from: location.pathname + location.search }} />;
  }
  return <>{children}</>;
}

export function ForbiddenPage({ requiredPermission }: { requiredPermission?: string }) {
  const navigate = useNavigate();
  const description = requiredPermission
    ? `当前账号缺少所需权限：${permissionLabel(requiredPermission)}。如需访问，请联系管理员调整角色。`
    : '当前账号无权访问该页面。如需访问，请联系管理员调整角色。';
  return (
    <Result
      status="403"
      title="403 无权限访问"
      subTitle={description}
      extra={<Button type="primary" onClick={() => navigate('/topology')}>返回首页</Button>}
    />
  );
}

export function RequirePermission({ permission, children }: { permission: string; children: ReactNode }) {
  const { hasPermission } = useAuth();
  if (!hasPermission(permission)) {
    return <ForbiddenPage requiredPermission={permission} />;
  }
  return <>{children}</>;
}

export function NotFoundPage() {
  const navigate = useNavigate();
  return (
    <Result
      status="404"
      title="404 页面不存在"
      subTitle="请检查地址是否正确，或从左侧菜单重新进入。"
      extra={<Button type="primary" onClick={() => navigate('/topology')}>返回首页</Button>}
    />
  );
}

export function PlaceholderPage({ title, milestone, description }: { title: string; milestone: string; description?: string }) {
  return (
    <Result
      status="info"
      title={`${title}（${milestone} 提供）`}
      subTitle={description ?? `该功能计划在 ${milestone} 里程碑交付，M0 仅提供页面骨架与入口。`}
    />
  );
}
