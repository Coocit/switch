// 主框架：顶栏（产品名、站点切换、档位状态条、全局搜索、实时通道、告警铃铛、用户菜单）+ 侧栏菜单 + 内容区。
// 同时建立 WebSocket 连接，收到事件后刷新对应查询缓存，并对新告警弹出右上角通知（08 §4.3）。

import { useMemo, useState } from 'react';
import {
  App as AntdApp,
  Badge,
  Button,
  Dropdown,
  Input,
  Layout,
  Menu,
  Select,
  Space,
  Tag,
  Tooltip,
  type MenuProps,
} from 'antd';
import {
  AlertOutlined,
  ApartmentOutlined,
  ApiOutlined,
  BellOutlined,
  FileSearchOutlined,
  FileTextOutlined,
  HddOutlined,
  LineChartOutlined,
  LogoutOutlined,
  SettingOutlined,
  ToolOutlined,
} from '@ant-design/icons';
import { Outlet, useLocation, useNavigate } from 'react-router-dom';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api } from '../shared/api/http';
import type { AlarmEvent, PageResult, SiteStatusView } from '../shared/api/types';
import { StatusBadge } from '../shared/components/StatusBadge';
import { tunnelStateMeta } from '../shared/utils/status';
import { useAuth } from '../shared/auth/AuthContext';
import { useWsEvents } from '../shared/ws/useWs';
import { ALL_SITES, useSite } from './SiteContext';
import { SlotBanner } from './SlotBanner';

export function AppLayout() {
  const { user, logout, hasPermission } = useAuth();
  const { sites, selectedSiteId, selectedSite, setSelectedSiteId } = useSite();
  const navigate = useNavigate();
  const location = useLocation();
  const queryClient = useQueryClient();
  const { notification } = AntdApp.useApp();

  const [openKeys, setOpenKeys] = useState<string[]>(() => (location.pathname.startsWith('/settings') ? ['settings'] : []));

  const statusQuery = useQuery({
    queryKey: ['site-status', selectedSiteId],
    queryFn: () => api.get<SiteStatusView>(`/api/v1/sites/${selectedSiteId}/status`),
    enabled: !!selectedSiteId,
    refetchInterval: 30_000,
  });

  const openAlarmsQuery = useQuery({
    queryKey: ['alarms', 'open', selectedSiteId],
    queryFn: () =>
      api.get<PageResult<AlarmEvent>>('/api/v1/alarms', {
        state: 'open',
        siteId: selectedSiteId ?? undefined,
        page: 1,
        size: 5,
      }),
    enabled: hasPermission('alarm:read'),
  });

  const wsStatus = useWsEvents((event) => {
    // 站点范围过滤：选中具体站点时只处理该站点（或全局）事件
    if (event.siteId && selectedSiteId && event.siteId !== selectedSiteId) {
      return;
    }
    switch (event.topic) {
      case 'device.status':
        void queryClient.invalidateQueries({ queryKey: ['devices'] });
        void queryClient.invalidateQueries({ queryKey: ['topology'] });
        void queryClient.invalidateQueries({ queryKey: ['site-status'] });
        break;
      case 'alarm.raised':
      case 'alarm.recovered':
        void queryClient.invalidateQueries({ queryKey: ['alarms'] });
        void queryClient.invalidateQueries({ queryKey: ['device-alarms'] });
        if (event.topic === 'alarm.raised') {
          const payload = event.payload;
          notification.warning({
            key: `alarm-${String(payload.alarmId ?? '')}`,
            message: `新告警 ${String(payload.level ?? '')}`,
            description: String(payload.title ?? ''),
            onClick: () => navigate('/alarms'),
          });
        }
        break;
      case 'site.slot':
        void queryClient.invalidateQueries({ queryKey: ['site-status'] });
        break;
      case 'topology.changed':
        void queryClient.invalidateQueries({ queryKey: ['topology'] });
        break;
      case 'site.tunnel':
        void queryClient.invalidateQueries({ queryKey: ['site-status'] });
        break;
      case 'task.progress':
        void queryClient.invalidateQueries({ queryKey: ['devices'] });
        break;
      default:
        break;
    }
  });

  const wsLabel = wsStatus === 'open' ? '实时已连接' : wsStatus === 'connecting' ? '实时连接中' : '实时已断开';

  const menuItems = useMemo<MenuProps['items']>(() => {
    const items: NonNullable<MenuProps['items']> = [];
    if (hasPermission('topology:read')) {
      items.push({ key: '/topology', icon: <ApartmentOutlined />, label: '拓扑' });
    }
    if (hasPermission('device:read')) {
      items.push({ key: '/devices', icon: <HddOutlined />, label: '设备' });
      items.push({ key: '/metrics', icon: <LineChartOutlined />, label: '监控' });
    }
    if (hasPermission('alarm:read')) {
      items.push({ key: '/alarms', icon: <AlertOutlined />, label: '告警' });
    }
    if (hasPermission('audit:read')) {
      items.push({ key: '/logs', icon: <FileSearchOutlined />, label: '日志与记录' });
    }
    items.push({ key: '/reports', icon: <FileTextOutlined />, label: '报告' });
    if (hasPermission('tools:use')) {
      items.push({ key: '/tools', icon: <ToolOutlined />, label: '网络工具' });
    }
    const settingsChildren: NonNullable<MenuProps['items']> = [{ key: '/settings/sites', label: '站点与采集器' }];
    if (hasPermission('token:manage')) {
      settingsChildren.push({ key: '/settings/tokens', label: '令牌' });
    }
    if (hasPermission('setting:manage')) {
      settingsChildren.push({ key: '/settings/secrets', label: '密钥管理' });
    }
    settingsChildren.push({ key: '/settings/about', label: '关于' });
    items.push({ key: 'settings', icon: <SettingOutlined />, label: '系统设置', children: settingsChildren });
    return items;
  }, [hasPermission]);

  const siteOptions = useMemo(
    () => [
      ...(user?.allSites ? [{ value: ALL_SITES, label: '全部站点' }] : []),
      ...sites.map((s) => ({ value: s.id, label: s.name })),
    ],
    [sites, user],
  );

  const handleLogout = async () => {
    await logout();
    queryClient.clear();
    navigate('/login', { replace: true });
  };

  return (
    <Layout className="app-shell">
      <Layout.Header className="app-header">
        <Button type="link" className="app-brand" onClick={() => navigate('/topology')} aria-label="返回首页">
          NetOps 网络监控平台
        </Button>
        <Space size={12} align="center">
          <Select
            aria-label="切换站点"
            style={{ width: 180 }}
            size="small"
            placeholder="选择站点"
            value={selectedSiteId ?? (user?.allSites ? ALL_SITES : undefined)}
            options={siteOptions}
            onChange={(value) => setSelectedSiteId(value === ALL_SITES ? null : value)}
          />
          <SlotBanner status={statusQuery.data} timeZone={selectedSite?.timezone} />
          {statusQuery.data?.tunnelStatus && (
            <Tooltip title={statusQuery.data.tunnelStatus.message}>
              <span data-testid="tunnel-banner">
                <StatusBadge
                  label={tunnelStateMeta(statusQuery.data.tunnelStatus.state).label}
                  color={tunnelStateMeta(statusQuery.data.tunnelStatus.state).color}
                  pill
                />
              </span>
            </Tooltip>
          )}
        </Space>
        <div className="app-header-right">
          <Input.Search
            aria-label="全局搜索"
            placeholder="搜索设备名称或 IP"
            allowClear
            size="small"
            style={{ width: 200 }}
            onSearch={(value) => navigate(`/devices?keyword=${encodeURIComponent(value.trim())}`)}
          />
          <Tooltip title={`WebSocket 事件通道：${wsLabel}`}>
            <Tag color={wsStatus === 'open' ? 'green' : 'default'} icon={<ApiOutlined />} data-testid="ws-status">
              {wsLabel}
            </Tag>
          </Tooltip>
          {hasPermission('alarm:read') && (
            <Badge count={openAlarmsQuery.data?.total ?? 0} size="small" overflowCount={99}>
              <Button
                type="text"
                size="small"
                icon={<BellOutlined />}
                aria-label="活跃告警"
                onClick={() => navigate('/alarms?state=open')}
              />
            </Badge>
          )}
          <Dropdown
            menu={{
              items: [{ key: 'logout', icon: <LogoutOutlined />, label: '退出登录' }],
              onClick: ({ key }) => {
                if (key === 'logout') {
                  void handleLogout();
                }
              },
            }}
          >
            <Button type="text" size="small">
              {user?.displayName || user?.username}（{user?.roleName}）
            </Button>
          </Dropdown>
        </div>
      </Layout.Header>
      <Layout>
        <Layout.Sider theme="light" width={180} className="app-sider">
          <Menu
            mode="inline"
            items={menuItems}
            selectedKeys={[location.pathname]}
            openKeys={openKeys}
            onOpenChange={(keys) => setOpenKeys(keys as string[])}
            onClick={({ key }) => {
              if (key.startsWith('/')) {
                navigate(key);
              }
            }}
            style={{ height: '100%', borderInlineEnd: 0 }}
          />
        </Layout.Sider>
        <Layout.Content className="app-content">
          <Outlet />
        </Layout.Content>
      </Layout>
    </Layout>
  );
}
