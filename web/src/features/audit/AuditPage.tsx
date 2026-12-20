// 日志与记录页（M0 仅实现审计检索 /api/v1/records/audit，需 audit:read 权限；其余 7 类记录属 M1）。

import { useMemo, useState } from 'react';
import { Alert, Button, Input, Select, Space, Table, Typography } from 'antd';
import { useQuery } from '@tanstack/react-query';
import { api, describeError } from '../../shared/api/http';
import type { AuditEntry, AuditRecordView } from '../../shared/api/types';
import { useSite } from '../../app/SiteContext';
import { formatDateTime } from '../../shared/utils/format';

const LIMIT = 50;

const RANGE_OPTIONS = [
  { value: '', label: '全部时间', ms: 0 },
  { value: '1h', label: '最近 1 小时', ms: 3_600_000 },
  { value: '24h', label: '最近 24 小时', ms: 24 * 3_600_000 },
  { value: '7d', label: '最近 7 天', ms: 7 * 24 * 3_600_000 },
];

function prettyJson(text: string | null): string {
  if (!text) {
    return '—';
  }
  try {
    return JSON.stringify(JSON.parse(text), null, 2);
  } catch {
    return text;
  }
}

export function AuditPage() {
  const { sites, selectedSiteId } = useSite();
  const [action, setAction] = useState('');
  const [objectType, setObjectType] = useState('');
  const [range, setRange] = useState('');
  const [offset, setOffset] = useState(0);
  const [applied, setApplied] = useState({ action: '', objectType: '', range: '' });

  const siteName = useMemo(() => new Map(sites.map((s) => [s.id, s.name])), [sites]);
  const timeZone = sites.find((s) => s.id === selectedSiteId)?.timezone ?? 'Asia/Shanghai';
  const rangeMs = RANGE_OPTIONS.find((r) => r.value === applied.range)?.ms ?? 0;

  const query = useQuery({
    queryKey: ['audit', selectedSiteId, applied.action, applied.objectType, applied.range, offset],
    queryFn: () => {
      const from = rangeMs > 0 ? Date.now() - rangeMs : undefined;
      return api.get<AuditRecordView>('/api/v1/records/audit', {
        siteId: selectedSiteId ?? undefined,
        action: applied.action || undefined,
        objectType: applied.objectType || undefined,
        from,
        limit: LIMIT,
        offset,
      });
    },
  });

  const apply = () => {
    setOffset(0);
    setApplied({ action: action.trim(), objectType: objectType.trim(), range });
  };

  const errorInfo = query.error ? describeError(query.error) : null;
  const items = query.data?.items ?? [];
  const count = query.data?.count ?? 0;
  const hasMore = count >= LIMIT;

  const columns = [
    { title: '时间', dataIndex: 'at', width: 160, render: (v: number) => formatDateTime(v, timeZone) },
    { title: '操作人', dataIndex: 'userId', width: 140, render: (v: string | null) => v || '—' },
    { title: '动作', dataIndex: 'action', width: 160 },
    {
      title: '对象',
      key: 'object',
      width: 200,
      render: (_: unknown, r: AuditEntry) => (r.objectType ? `${r.objectType}${r.objectId ? `:${r.objectId}` : ''}` : '—'),
    },
    { title: '站点', dataIndex: 'siteId', width: 110, render: (v: string | null) => (v ? siteName.get(v) ?? v : '—') },
    { title: '来源 IP', dataIndex: 'ip', width: 120, render: (v: string | null) => v || '—' },
    { title: '追踪号', dataIndex: 'traceId', width: 180, ellipsis: true, render: (v: string | null) => v || '—' },
  ];

  return (
    <div className="page-card">
      <Space direction="vertical" size={12} style={{ width: '100%' }}>
        <Alert
          type="info"
          showIcon
          message="M0 仅提供审计记录检索；Syslog、Trap、任务、报告、登录、系统等其余记录类型将在 M1 提供。"
        />
        <Space wrap>
          <Input
            aria-label="动作"
            placeholder="动作，例如 device.create"
            allowClear
            style={{ width: 200 }}
            value={action}
            onChange={(e) => setAction(e.target.value)}
            onPressEnter={apply}
          />
          <Input
            aria-label="对象类型"
            placeholder="对象类型，例如 device"
            allowClear
            style={{ width: 180 }}
            value={objectType}
            onChange={(e) => setObjectType(e.target.value)}
            onPressEnter={apply}
          />
          <Select
            aria-label="时间范围"
            style={{ width: 130 }}
            value={range}
            options={RANGE_OPTIONS.map((r) => ({ value: r.value, label: r.label }))}
            onChange={(value) => setRange(value)}
          />
          <Button type="primary" onClick={apply}>
            查询
          </Button>
        </Space>

        {errorInfo && (
          <Alert
            type="error"
            showIcon
            message={`查询审计记录失败：${errorInfo.message}`}
            description={errorInfo.traceId ? `追踪号：${errorInfo.traceId}` : undefined}
          />
        )}

        <Table<AuditEntry>
          size="small"
          rowKey="id"
          loading={query.isLoading}
          dataSource={items}
          columns={columns}
          pagination={false}
          scroll={{ x: 1000 }}
          locale={{ emptyText: '暂无审计记录' }}
          expandable={{
            expandedRowRender: (record) => (
              <Space direction="vertical" size={4} style={{ width: '100%' }}>
                <Typography.Text strong>变更前</Typography.Text>
                <pre style={{ margin: 0, whiteSpace: 'pre-wrap' }}>{prettyJson(record.before)}</pre>
                <Typography.Text strong>变更后</Typography.Text>
                <pre style={{ margin: 0, whiteSpace: 'pre-wrap' }}>{prettyJson(record.after)}</pre>
              </Space>
            ),
          }}
        />

        <Space>
          <Button disabled={offset === 0} onClick={() => setOffset(Math.max(0, offset - LIMIT))}>
            上一页
          </Button>
          <Button disabled={!hasMore} onClick={() => setOffset(offset + LIMIT)}>
            下一页
          </Button>
          <Typography.Text type="secondary">
            本页 {count} 条，偏移 {offset}
          </Typography.Text>
        </Space>
      </Space>
    </div>
  );
}
