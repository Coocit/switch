// 路由表：登录页 + 受保护的主框架；各页面按权限点守卫（无权限显示 403 页并说明所需权限）。

import { Navigate, Route, Routes } from 'react-router-dom';
import { ForbiddenPage, NotFoundPage, PlaceholderPage, RequireAuth, RequirePermission } from './guards';
import { AppLayout } from './AppLayout';
import { SiteProvider } from './SiteContext';
import { LoginPage } from '../features/login/LoginPage';
import { TopologyPage } from '../features/topology/TopologyPage';
import { DeviceListPage } from '../features/device/DeviceListPage';
import { MetricsPage } from '../features/metrics/MetricsPage';
import { AlarmListPage } from '../features/alarm/AlarmListPage';
import { AuditPage } from '../features/audit/AuditPage';
import { ToolsPage } from '../features/tools/ToolsPage';
import { SitesPage } from '../features/settings/SitesPage';
import { TokensPage } from '../features/settings/TokensPage';
import { SecretsPage } from '../features/settings/SecretsPage';
import { AboutPage } from '../features/settings/AboutPage';

export function AppRoutes() {
  return (
    <Routes>
      <Route path="/login" element={<LoginPage />} />
      <Route
        element={
          <RequireAuth>
            <SiteProvider>
              <AppLayout />
            </SiteProvider>
          </RequireAuth>
        }
      >
        <Route index element={<Navigate to="/topology" replace />} />
        <Route
          path="topology"
          element={
            <RequirePermission permission="topology:read">
              <TopologyPage />
            </RequirePermission>
          }
        />
        <Route
          path="devices"
          element={
            <RequirePermission permission="device:read">
              <DeviceListPage />
            </RequirePermission>
          }
        />
        <Route
          path="metrics"
          element={
            <RequirePermission permission="device:read">
              <MetricsPage />
            </RequirePermission>
          }
        />
        <Route
          path="alarms"
          element={
            <RequirePermission permission="alarm:read">
              <AlarmListPage />
            </RequirePermission>
          }
        />
        <Route
          path="logs"
          element={
            <RequirePermission permission="audit:read">
              <AuditPage />
            </RequirePermission>
          }
        />
        <Route path="reports" element={<PlaceholderPage title="报告" milestone="M2" />} />
        <Route
          path="tools"
          element={
            <RequirePermission permission="tools:use">
              <ToolsPage />
            </RequirePermission>
          }
        />
        <Route path="settings">
          <Route index element={<Navigate to="/settings/sites" replace />} />
          <Route path="sites" element={<SitesPage />} />
          <Route
            path="tokens"
            element={
              <RequirePermission permission="token:manage">
                <TokensPage />
              </RequirePermission>
            }
          />
          <Route
            path="secrets"
            element={
              <RequirePermission permission="setting:manage">
                <SecretsPage />
              </RequirePermission>
            }
          />
          <Route path="about" element={<AboutPage />} />
          <Route path="users" element={<PlaceholderPage title="用户与角色" milestone="M1" />} />
          <Route path="trading" element={<PlaceholderPage title="交易日历与交易保护" milestone="M1" />} />
          <Route path="notifications" element={<PlaceholderPage title="通知" milestone="M1" />} />
          <Route path="storage" element={<PlaceholderPage title="存储" milestone="M2" />} />
          <Route path="ai" element={<PlaceholderPage title="AI 助手" milestone="M5" />} />
        </Route>
        <Route path="403" element={<ForbiddenPage />} />
        <Route path="*" element={<NotFoundPage />} />
      </Route>
    </Routes>
  );
}
