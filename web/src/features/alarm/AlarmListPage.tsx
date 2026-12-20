// 告警列表页（08 §3.3）：级别色条 + 状态标签 + 筛选 + 确认 / 清除 / 详情；交易时段显示“仅即时推送 P1”提示。

import { useMemo, useState } from 'react';
import { Alert, App as AntdApp, Button, Input, Modal, Select, Space, Table, Tooltip, Typography } from 'antd';
import { useSearchParams } from 'react-router-dom';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, describeError } from '../../shared/api/http';
import type { AlarmEvent, DeviceView, PageResult, SiteStatusView } from '../../shared/api/types';
import { useAuth } from '../../shared/auth/AuthContext';
import { StatusBadge } from '../../shared/components/StatusBadge';
import { formatDateTime, formatRelative } from '../../shared/utils/format';
import { alarmLevelMeta, alarmStateMeta } from '../../shared/utils/status';
import { useSite } from '../../app/SiteContext';
import { AlarmDrawer } from './AlarmDrawer';

const PAGE_SIZE = 20;

const STATE_OPTIONS = [
  { value: 'open', label: '未关闭（待触发 / 活跃 / 已确认）' },
  { value: 'active', label: '活跃' },
  { value: 'acked', label: '已确认' },
  { value: 'pending', label: '待触发' },
  { value: 'recovered', label: '已恢复' },
  { value: 'cleared', label: '已清除' },
];

const LEVEL_OPTIONS = [
  { value: 'P1', label: 'P1 严重' },
  { value: 'P2', label: 'P2 重要' },
  { value: 'P3', label: 'P3 次要' },
  { value: 'P4', label: 'P4 提示' },
];

export const ALARM_RANGE_OPTIONS = [
  { value: '', label: '全部时间', ms: 0 },
  { value: '1h', label: '最近 1 小时', ms: 3_600_000 },
  { value: '24h', label: '最近 24 小时', ms: 24 * 3_600_000 },
  { value: '7d', label: '最近 7 天', ms: 7 * 24 * 3_600_000 },
];

export function AlarmListPage() {
  const { user, hasPermission } = useAuth();
  const { sites, selectedSiteId, selectedSite } = useSite();
  const [searchParams, setSearchParams] = useSearchParams();
  const queryClient = useQueryClient();
  const { message, modal } = AntdApp.useApp();
  const [detail, setDetail] = useState<AlarmEvent | null>(null);
  const [ackTarget, setAckTarget] = useState<AlarmEvent | null>(null);
  const [ackNote, setAckNote] = useState('');
  const [ackSaving, setAckSaving] = useState(false);

  const state = searchParams.get('state') ?? '';
  const level = searchParams.get('level') ?? '';
  const range = searchParams.get('range') ?? '';
  const siteFilter = searchParams.get('siteId') ?? selectedSiteId ?? '';
  const page = Math.max(1, Number(searchParams.get('page') ?? '1') || 1);
  const canHandle = hasPermission('alarm:handle');

  const rangeMs = ALARM_RANGE_OPTIONS.find((r) => r.value === range)?.ms ?? 0;
  const timeZone = sites.find((s) => s.id === siteFilter)?.timezone ?? selectedSite?.timezone ?? 'Asia/Shanghai';

  const updateParams = (patch: Record<string, string | null>) => {
    const next = new URLSearchParams(searchParams);
    Object.entries(patch).forEach(([key, value]) => {
      if (value === null || value === '') {
        next.delete(key);
      } else {
        next.set(key, value);
      }
    });
    setSearchParams(next, { replace: true });
  };

  const alarmsQuery = useQuery({
    queryKey: ['alarms', 'list', siteFilter, state, level, range, page],
    queryFn: () => {
      const from = rangeMs > 0 ? Date.now() - rangeMs : undefined;
      return api.get<PageResult<AlarmEvent>>('/api/v1/alarms', {
        state: state || undefined,
        level: level || undefined,
        siteId: siteFilter || undefined,
        from,
        page,
        size: PAGE_SIZE,
      });
    },
  });

  const devicesQuery = useQuery({
    queryKey: ['devices', 'all', siteFilter],
    queryFn: () => api.get<PageResult<DeviceView>>('/api/v1/devices', { siteId: siteFilter || undefined, size: 200 }),
  });

  const statusQuery = useQuery({
    queryKey: ['site-status', siteFilter || null],
    queryFn: () => api.get<SiteStatusView>(`/api/v1/sites/${siteFilter}/status`),
    enabled: !!siteFilter,
  });

  const siteName = useMemo(() => new Map(sites.map((s) => [s.id, s.name])), [sites]);
  const deviceName = useMemo(() => new Map((devicesQuery.data?.items ?? []).map((d) => [d.id, d.name])), [devicesQuery.data]);
  const errorInfo = alarmsQuery.error ? describeError(alarmsQuery.error) : null;

  const refreshAlarms = () => {
    void queryClient.invalidateQueries({ queryKey: ['alarms'] });
    void queryClient.invalidateQueries({ queryKey: ['device-alarms'] });
  };

  const submitAck = async () => {
    if (!ackTarget) {
      return;
    }
    setAckSaving(true);
    try {
      const updated = await api.post<AlarmEvent>(`/api/v1/alarms/${ackTarget.id}/ack`, { note: ackNote.trim() || null });
      message.success('告警已确认');
      setAckTarget(null);
      setAckNote('');
      if (detail?.id === updated.id) {
        setDetail(updated);
      }
      refreshAlarms();
    } catch (e) {
      const info = describeError(e);
      message.error(`${info.message}${info.traceId ? `（追踪号：${info.traceId}）` : ''}`);
    } finally {
      setAckSaving(false);
    }
  };

  const confirmClear = (alarm: AlarmEvent) => {
    modal.confirm({
      title: `清除告警：${alarm.title}`,
      content: '清除后该告警将归档为“已清除”，不再出现在未关闭列表中。是否继续？',
      okText: '确认清除',
      okButtonProps: { danger: true },
      cancelText: '取消',
      onOk: async () => {
        try {
          const updated = await api.post<AlarmEvent>(`/api/v1/alarms/${alarm.id}/clear`);
          message.success('告警已清除');
          if (detail?.id === updated.id) {
            setDetail(updated);
          }
          refreshAlarms();
        } catch (e) {
          const info = describeError(e);
          message.error(`${info.message}${info.traceId ? `（追踪号：${info.traceId}）` : ''}`);
        }
      },
    });
  };

  const columns = [
    {
      title: '级别',
      dataIndex: 'level',
      width: 100,
      render: (value: string) => {
        const meta = alarmLevelMeta(value);
        return <StatusBadge label={meta.label} color={meta.color} />;
      },
    },
    {
      title: '状态',
      dataIndex: 'state',
      width: 90,
      render: (value: string) => {
        const meta = alarmStateMeta(value);
        return <StatusBadge label={meta.label} color={meta.color} />;
      },
    },
    {
      title: '标题',
      dataIndex: 'title',
      ellipsis: true,
      render: (value: string, r: AlarmEvent) => (
        <Typography.Link onClick={() => setDetail(r)}>{value}</Typography.Link>
      ),
    },
    {
      title: '设备',
      dataIndex: 'deviceId',
      width: 140,
      render: (value: string | null) => (value ? deviceName.get(value) ?? value : '—'),
    },
    { title: '站点', dataIndex: 'siteId', width: 120, render: (value: string) => siteName.get(value) ?? value },
    {
      title: '首次时间',
      dataIndex: 'firstAt',
      width: 130,
      render: (value: number) => (
        <Tooltip title={formatDateTime(value, timeZone)}>
          <span>{formatRelative(value)}</span>
        </Tooltip>
      ),
    },
    {
      title: '最近时间',
      dataIndex: 'lastAt',
      width: 130,
      render: (value: number) => (
        <Tooltip title={formatDateTime(value, timeZone)}>
          <span>{formatRelative(value)}</span>
        </Tooltip>
      ),
    },
    { title: '次数', dataIndex: 'count', width: 60 },
    {
      title: '操作',
      key: 'actions',
      width: 180,
      render: (_: unknown, r: AlarmEvent) => (
        <Space size={4}>
          <Button type="link" size="small" onClick={() => setDetail(r)}>
            详情
          </Button>
          {canHandle && r.state !== 'acked' && r.state !== 'cleared' && (
            <Button
              type="link"
              size="small"
              onClick={() => {
                setAckNote('');
                setAckTarget(r);
              }}
            >
              确认
            </Button>
          )}
          {canHandle && r.state !== 'cleared' && (
            <Button type="link" size="small" danger onClick={() => confirmClear(r)}>
              清除
            </Button>
          )}
        </Space>
      ),
    },
  ];

  return (
    <div className="page-card">
      {statusQuery.data?.protectedSlot && (
        <Alert
          style={{ marginBottom: 12 }}
          type="info"
          showIcon
          message="交易时段仅即时推送 P1；其余告警 15:00 后汇总"
        />
      )}
      <div className="page-toolbar">
        {user?.allSites && (
          <Select
            aria-label="按站点筛选"
            style={{ width: 150 }}
            value={siteFilter}
            options={[{ value: '', label: '全部站点' }, ...sites.map((s) => ({ value: s.id, label: s.name }))]}
            onChange={(value) => updateParams({ siteId: value || null, page: null })}
          />
        )}
        <Select
          aria-label="按状态筛选"
          style={{ width: 200 }}
          value={state}
          options={[{ value: '', label: '全部状态' }, ...STATE_OPTIONS]}
          onChange={(value) => updateParams({ state: value || null, page: null })}
        />
        <Select
          aria-label="按级别筛选"
          style={{ width: 120 }}
          value={level}
          options={[{ value: '', label: '全部级别' }, ...LEVEL_OPTIONS]}
          onChange={(value) => updateParams({ level: value || null, page: null })}
        />
        <Select
          aria-label="按时间范围筛选"
          style={{ width: 130 }}
          value={range}
          options={ALARM_RANGE_OPTIONS.map((r) => ({ value: r.value, label: r.label }))}
          onChange={(value) => updateParams({ range: value || null, page: null })}
        />
      </div>

      {errorInfo && (
        <Typography.Paragraph type="danger">
          加载告警失败：{errorInfo.message}
          {errorInfo.traceId ? `（追踪号：${errorInfo.traceId}）` : ''}
        </Typography.Paragraph>
      )}

      <Table<AlarmEvent>
        size="small"
        rowKey="id"
        loading={alarmsQuery.isLoading}
        dataSource={alarmsQuery.data?.items ?? []}
        columns={columns}
        pagination={{
          current: page,
          pageSize: PAGE_SIZE,
          total: alarmsQuery.data?.total ?? 0,
          showSizeChanger: false,
          showTotal: (total) => `共 ${total} 条`,
          onChange: (nextPage) => updateParams({ page: String(nextPage) }),
        }}
        locale={{ emptyText: '暂无告警' }}
        scroll={{ x: 1000 }}
      />

      <AlarmDrawer
        alarm={detail}
        open={!!detail}
        siteName={detail ? siteName.get(detail.siteId) : undefined}
        deviceName={detail?.deviceId ? deviceName.get(detail.deviceId) : undefined}
        timeZone={timeZone}
        canHandle={canHandle}
        onClose={() => setDetail(null)}
        onAck={(alarm) => {
          setAckNote('');
          setAckTarget(alarm);
        }}
        onClear={confirmClear}
      />

      <Modal
        open={!!ackTarget}
        title={`确认告警：${ackTarget?.title ?? ''}`}
        onCancel={() => setAckTarget(null)}
        onOk={() => void submitAck()}
        confirmLoading={ackSaving}
        okText="确认"
        cancelText="取消"
      >
        <Typography.Paragraph type="secondary">
          确认后告警状态变为“已确认”，仍会继续跟踪恢复；可填写处理说明（可选）。
        </Typography.Paragraph>
        <Input.TextArea
          aria-label="确认说明"
          rows={3}
          maxLength={500}
          value={ackNote}
          onChange={(e) => setAckNote(e.target.value)}
          placeholder="例如：已知晓，正在排查上联链路"
        />
      </Modal>
    </div>
  );
}
