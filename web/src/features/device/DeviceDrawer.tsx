// 设备详情抽屉（宽 480px）：概览（指标卡 + 30 分钟迷你曲线）/ 端口 / 指标 / 告警 / 日志（M2）。

import { Alert, Card, Descriptions, Drawer, Empty, List, Space, Tabs, Tag, Typography } from 'antd';
import { useQuery } from '@tanstack/react-query';
import { api, describeError } from '../../shared/api/http';
import type { AlarmEvent, DevicePortsView, DeviceView, PageResult } from '../../shared/api/types';
import { StatusBadge } from '../../shared/components/StatusBadge';
import { formatDateTime, formatNumber, formatPercent, formatRelative, formatUptimeTicks } from '../../shared/utils/format';
import { alarmLevelMeta, alarmStateMeta, categoryMeta, deviceStatusMeta, haRoleMeta } from '../../shared/utils/status';
import { MetricChart } from '../metrics/MetricChart';
import { latestValue, useMetricSeries } from '../metrics/useMetricSeries';
import { PortTable } from './PortTable';

const HALF_HOUR = 30 * 60_000;
const ONE_HOUR = 60 * 60_000;

export interface DeviceDrawerProps {
  deviceId: string | null;
  open: boolean;
  timeZone?: string;
  onClose: () => void;
}

export function DeviceDrawer({ deviceId, open, timeZone = 'Asia/Shanghai', onClose }: DeviceDrawerProps) {
  const enabled = open && !!deviceId;

  const deviceQuery = useQuery({
    queryKey: ['device', deviceId],
    queryFn: () => api.get<DeviceView>(`/api/v1/devices/${deviceId}`),
    enabled,
  });
  const portsQuery = useQuery({
    queryKey: ['ports', deviceId],
    queryFn: () => api.get<DevicePortsView>(`/api/v1/devices/${deviceId}/ports`),
    enabled,
  });
  const alarmsQuery = useQuery({
    queryKey: ['device-alarms', deviceId],
    queryFn: () =>
      api.get<PageResult<AlarmEvent>>('/api/v1/alarms', { deviceId: deviceId ?? undefined, page: 1, size: 5 }),
    enabled,
  });

  const cpu30 = useMetricSeries(deviceId, 'cpu_usage', HALF_HOUR, enabled);
  const mem30 = useMetricSeries(deviceId, 'mem_usage', HALF_HOUR, enabled);
  const sessions30 = useMetricSeries(deviceId, 'sessions', HALF_HOUR, enabled);
  const uptime30 = useMetricSeries(deviceId, 'sys_uptime', HALF_HOUR, enabled);
  const cpu1h = useMetricSeries(deviceId, 'cpu_usage', ONE_HOUR, enabled);
  const mem1h = useMetricSeries(deviceId, 'mem_usage', ONE_HOUR, enabled);

  const device = deviceQuery.data ?? null;
  const status = deviceStatusMeta(device?.lastStatus);
  const ha = haRoleMeta(device?.haRole);
  const category = categoryMeta(device?.category);
  const latestCpu = latestValue(cpu30.data);
  const latestMem = latestValue(mem30.data);
  const latestSessions = latestValue(sessions30.data);
  const latestUptime = latestValue(uptime30.data);
  const errorInfo = deviceQuery.error ? describeError(deviceQuery.error) : null;

  const overview = (
    <Space direction="vertical" size={12} style={{ width: '100%' }}>
      {errorInfo && (
        <Alert
          type="error"
          showIcon
          message={`加载设备失败：${errorInfo.message}`}
          description={errorInfo.traceId ? `追踪号：${errorInfo.traceId}` : undefined}
        />
      )}
      <div className="metric-cards">
        <div className="metric-card">
          <div className="metric-card-label">CPU</div>
          <div className="metric-card-value">{formatPercent(latestCpu)}</div>
        </div>
        <div className="metric-card">
          <div className="metric-card-label">内存</div>
          <div className="metric-card-value">{formatPercent(latestMem)}</div>
        </div>
        <div className="metric-card">
          <div className="metric-card-label">会话数</div>
          <div className="metric-card-value">{formatNumber(latestSessions, 0)}</div>
        </div>
        <div className="metric-card">
          <div className="metric-card-label">运行时间</div>
          <div className="metric-card-value" style={{ fontSize: 15 }}>
            {formatUptimeTicks(latestUptime)}
          </div>
        </div>
      </div>
      <Card size="small" title="CPU 使用率（30 分钟）">
        <MetricChart series={cpu30.data} title="CPU 使用率" unit="%" timeZone={timeZone} height={130} showTitle={false} loading={cpu30.isLoading} />
      </Card>
      <Card size="small" title="内存使用率（30 分钟）">
        <MetricChart series={mem30.data} title="内存使用率" unit="%" timeZone={timeZone} height={130} showTitle={false} color="#2E7D32" loading={mem30.isLoading} />
      </Card>
      {device && (
        <Descriptions size="small" column={1} bordered>
          <Descriptions.Item label="管理地址">{device.mgmtIp}</Descriptions.Item>
          <Descriptions.Item label="厂商 / 型号">{[device.vendor, device.model].filter(Boolean).join(' ') || '—'}</Descriptions.Item>
          <Descriptions.Item label="Profile">{device.effectiveProfile || device.profileCode || '—'}</Descriptions.Item>
          <Descriptions.Item label="SNMP 版本">{device.snmpVersion || '—'}</Descriptions.Item>
          <Descriptions.Item label="凭据">
            {device.credentialConfigured ? device.credentialRef || '已配置' : '未配置'}
          </Descriptions.Item>
          <Descriptions.Item label="HA">{device.haGroupId ? `${device.haGroupId}${device.haRole ? `（${device.haRole}）` : ''}` : '—'}</Descriptions.Item>
          <Descriptions.Item label="最近采集">
            {device.lastSeenAt ? `${formatRelative(device.lastSeenAt)}（${formatDateTime(device.lastSeenAt, timeZone)}）` : '—'}
          </Descriptions.Item>
        </Descriptions>
      )}
    </Space>
  );

  const metricsTab = (
    <Space direction="vertical" size={12} style={{ width: '100%' }}>
      <Card size="small" title="CPU 使用率（1 小时）">
        <MetricChart series={cpu1h.data} title="CPU 使用率" unit="%" timeZone={timeZone} height={160} showTitle={false} loading={cpu1h.isLoading} />
      </Card>
      <Card size="small" title="内存使用率（1 小时）">
        <MetricChart series={mem1h.data} title="内存使用率" unit="%" timeZone={timeZone} height={160} showTitle={false} color="#2E7D32" loading={mem1h.isLoading} />
      </Card>
      <Typography.Text type="secondary">更多指标与时间范围请在“监控”页选择。</Typography.Text>
    </Space>
  );

  const alarmsTab = (
    <List<AlarmEvent>
      size="small"
      loading={alarmsQuery.isLoading}
      dataSource={alarmsQuery.data?.items ?? []}
      locale={{ emptyText: <Empty description="暂无告警" image={Empty.PRESENTED_IMAGE_SIMPLE} /> }}
      renderItem={(alarm) => {
        const level = alarmLevelMeta(alarm.level);
        const state = alarmStateMeta(alarm.state);
        return (
          <List.Item>
            <Space direction="vertical" size={2}>
              <Space size={6} wrap>
                <StatusBadge label={level.label} color={level.color} />
                <StatusBadge label={state.label} color={state.color} />
                <Typography.Text strong>{alarm.title}</Typography.Text>
              </Space>
              <Typography.Text type="secondary">
                {formatDateTime(alarm.firstAt, timeZone)} · 最近 {formatDateTime(alarm.lastAt, timeZone)} · 次数 {alarm.count}
              </Typography.Text>
            </Space>
          </List.Item>
        );
      }}
    />
  );

  const tabs = [
    { key: 'overview', label: '概览', children: overview },
    { key: 'ports', label: '端口', children: <PortTable view={portsQuery.data} loading={portsQuery.isLoading} /> },
    { key: 'metrics', label: '指标', children: metricsTab },
    { key: 'alarms', label: '告警', children: alarmsTab },
    {
      key: 'logs',
      label: '日志',
      children: <Empty description="Syslog / Trap 记录属 M2，暂未提供" image={Empty.PRESENTED_IMAGE_SIMPLE} />,
    },
  ];

  return (
    <Drawer
      open={open}
      onClose={onClose}
      width={480}
      destroyOnHidden
      title={
        <Space size={8} wrap>
          <span>{device?.name ?? deviceId ?? '设备详情'}</span>
          {device && <StatusBadge label={status.label} color={status.color} />}
          {ha && <StatusBadge label={ha.label} color={ha.color} />}
        </Space>
      }
    >
      {device && (
        <Space size={6} wrap style={{ marginBottom: 12 }}>
          <Tag color={category.color}>{category.label}</Tag>
          {device.critical && <Tag color="red">核心设备</Tag>}
          {!device.enabled && <Tag>已停用</Tag>}
          <Typography.Text type="secondary">{device.mgmtIp}</Typography.Text>
        </Space>
      )}
      <Tabs size="small" items={tabs} />
    </Drawer>
  );
}
