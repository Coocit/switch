// 指标查询 Hook 与辅助函数：按时间窗口自动选择聚合步长，查询设备指标序列。

import { useQuery } from '@tanstack/react-query';
import { api } from '../../shared/api/http';
import type { MetricSeriesView } from '../../shared/api/types';

/** 可选指标（名称与 platform-core Profile 中的 metric name 一致）。 */
export interface MetricDef {
  name: string;
  label: string;
  unit: string;
}

export const METRIC_DEFS: MetricDef[] = [
  { name: 'cpu_usage', label: 'CPU 使用率', unit: '%' },
  { name: 'mem_usage', label: '内存使用率', unit: '%' },
  { name: 'temperature', label: '温度', unit: '°C' },
  { name: 'sessions', label: '会话数', unit: '个' },
  { name: 'session_rate_1', label: '会话新建速率', unit: '/s' },
  { name: 'sys_uptime', label: '运行时长', unit: 'ticks' },
];

export function metricDef(name: string): MetricDef {
  return METRIC_DEFS.find((m) => m.name === name) ?? { name, label: name, unit: '' };
}

/** 按时间窗口选择聚合步长（秒）：保证桶数不超过 300，最小 60 秒。 */
export function computeStep(windowMs: number): number {
  const buckets = Math.max(1, 300);
  return Math.max(60, Math.ceil(windowMs / 1000 / buckets));
}

/** 取序列中最后一个非空值。 */
export function latestValue(series: MetricSeriesView | null | undefined): number | null {
  if (!series) {
    return null;
  }
  for (let i = series.points.length - 1; i >= 0; i -= 1) {
    const v = series.points[i].value;
    if (v !== null && v !== undefined && Number.isFinite(v)) {
      return v;
    }
  }
  return null;
}

/** 序列统计：最新值、最大值、平均值、有效点数。 */
export function seriesStats(series: MetricSeriesView | null | undefined): {
  latest: number | null;
  max: number | null;
  avg: number | null;
  count: number;
} {
  const values = (series?.points ?? [])
    .map((p) => p.value)
    .filter((v): v is number => v !== null && v !== undefined && Number.isFinite(v));
  if (values.length === 0) {
    return { latest: null, max: null, avg: null, count: 0 };
  }
  const sum = values.reduce((acc, v) => acc + v, 0);
  return {
    latest: values[values.length - 1],
    max: Math.max(...values),
    avg: sum / values.length,
    count: values.length,
  };
}

export function useMetricSeries(deviceId: string | null | undefined, metric: string, rangeMs: number, enabled = true) {
  return useQuery({
    queryKey: ['metric', deviceId, metric, rangeMs],
    queryFn: () => {
      const to = Date.now();
      const from = to - rangeMs;
      return api.get<MetricSeriesView>(`/api/v1/devices/${deviceId}/metrics`, {
        metric,
        from,
        to,
        step: computeStep(rangeMs),
      });
    },
    enabled: enabled && !!deviceId,
    refetchInterval: 60_000,
  });
}
