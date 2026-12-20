// 监控页（M0 最小）：选择设备与指标，展示指定时间范围的曲线（CPU / 内存曲线上屏）；TopN 与大屏入口属 M1。

import { useMemo, useState } from 'react';
import { Alert, Card, Col, Empty, Radio, Row, Select, Space, Statistic, Typography } from 'antd';
import { useSearchParams } from 'react-router-dom';
import { useQuery } from '@tanstack/react-query';
import { api, describeError } from '../../shared/api/http';
import type { DeviceView, PageResult } from '../../shared/api/types';
import { useSite } from '../../app/SiteContext';
import { formatNumber } from '../../shared/utils/format';
import { MetricChart } from './MetricChart';
import { METRIC_DEFS, computeStep, metricDef, seriesStats, useMetricSeries } from './useMetricSeries';

export const RANGE_OPTIONS = [
  { label: '1 小时', value: '1h', ms: 3_600_000 },
  { label: '6 小时', value: '6h', ms: 6 * 3_600_000 },
  { label: '24 小时', value: '24h', ms: 24 * 3_600_000 },
  { label: '7 天', value: '7d', ms: 7 * 24 * 3_600_000 },
];

export function rangeMsOf(value: string): number {
  return RANGE_OPTIONS.find((r) => r.value === value)?.ms ?? 3_600_000;
}

export function MetricsPage() {
  const { selectedSiteId, selectedSite } = useSite();
  const [searchParams, setSearchParams] = useSearchParams();
  const [range, setRange] = useState('1h');
  const metricName = searchParams.get('metric') ?? 'cpu_usage';
  const timeZone = selectedSite?.timezone ?? 'Asia/Shanghai';

  const devicesQuery = useQuery({
    queryKey: ['devices', 'all', selectedSiteId],
    queryFn: () => api.get<PageResult<DeviceView>>('/api/v1/devices', { siteId: selectedSiteId ?? undefined, size: 200 }),
  });
  const devices = useMemo(() => devicesQuery.data?.items ?? [], [devicesQuery.data]);
  const deviceId = searchParams.get('deviceId') ?? devices[0]?.id ?? null;
  const rangeMs = rangeMsOf(range);
  const def = metricDef(metricName);

  const seriesQuery = useMetricSeries(deviceId, metricName, rangeMs, !!deviceId);
  const stats = seriesStats(seriesQuery.data);

  const updateParam = (key: string, value: string | null) => {
    const next = new URLSearchParams(searchParams);
    if (value === null || value === '') {
      next.delete(key);
    } else {
      next.set(key, value);
    }
    setSearchParams(next, { replace: true });
  };

  return (
    <div className="page-card">
      <Space direction="vertical" size={12} style={{ width: '100%' }}>
        <Space wrap>
          <Typography.Text strong>监控曲线</Typography.Text>
          <Select
            aria-label="选择设备"
            style={{ width: 240 }}
            placeholder="选择设备"
            value={deviceId ?? undefined}
            loading={devicesQuery.isLoading}
            options={devices.map((d) => ({ value: d.id, label: `${d.name}（${d.mgmtIp}）` }))}
            onChange={(value) => updateParam('deviceId', value)}
            showSearch
            optionFilterProp="label"
          />
          <Select
            aria-label="选择指标"
            style={{ width: 180 }}
            value={metricName}
            options={METRIC_DEFS.map((m) => ({ value: m.name, label: m.label }))}
            onChange={(value) => updateParam('metric', value)}
          />
          <Radio.Group value={range} onChange={(e) => setRange(e.target.value as string)} optionType="button" size="small">
            {RANGE_OPTIONS.map((r) => (
              <Radio.Button key={r.value} value={r.value}>
                {r.label}
              </Radio.Button>
            ))}
          </Radio.Group>
          <Typography.Text type="secondary">
            聚合步长 {computeStep(rangeMs)} 秒 · 时区 {timeZone}
          </Typography.Text>
        </Space>

        {!selectedSiteId && (
          <Alert type="info" showIcon message="当前为“全部站点”视图，请先在顶栏选择具体站点后再查看设备指标。" />
        )}

        {seriesQuery.error && (
          <Alert
            type="error"
            showIcon
            message={`指标查询失败：${describeError(seriesQuery.error).message}`}
            description={describeError(seriesQuery.error).traceId ? `追踪号：${describeError(seriesQuery.error).traceId}` : undefined}
          />
        )}

        {!deviceId ? (
          <Empty description="暂无设备，请先在“设备”页新增或导入设备" />
        ) : (
          <Row gutter={[12, 12]}>
            <Col xs={24} lg={16}>
              <Card size="small" title={`${devices.find((d) => d.id === deviceId)?.name ?? deviceId} · ${def.label}`}>
                <MetricChart
                  series={seriesQuery.data}
                  title={def.label}
                  unit={def.unit}
                  timeZone={timeZone}
                  height={360}
                  loading={seriesQuery.isLoading}
                />
              </Card>
            </Col>
            <Col xs={24} lg={8}>
              <Card size="small" title="区间统计">
                <Space size={24} wrap>
                  <Statistic title="最新值" value={stats.latest === null ? '—' : `${formatNumber(stats.latest, 2)} ${def.unit}`} />
                  <Statistic title="最大值" value={stats.max === null ? '—' : `${formatNumber(stats.max, 2)} ${def.unit}`} />
                  <Statistic title="平均值" value={stats.avg === null ? '—' : `${formatNumber(stats.avg, 2)} ${def.unit}`} />
                  <Statistic title="有效点数" value={stats.count} />
                </Space>
                <Alert
                  style={{ marginTop: 16 }}
                  type="info"
                  showIcon
                  message="TopN 排序、流量图与大屏入口将在 M1 提供。"
                />
              </Card>
            </Col>
          </Row>
        )}
      </Space>
    </div>
  );
}
