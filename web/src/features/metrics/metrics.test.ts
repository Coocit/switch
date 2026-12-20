import { describe, expect, it } from 'vitest';
import type { MetricSeriesView } from '../../shared/api/types';
import { buildMetricOption } from './MetricChart';
import { computeStep, latestValue, seriesStats } from './useMetricSeries';

const series: MetricSeriesView = {
  deviceId: 'd1',
  metric: 'cpu_usage',
  portId: 0,
  from: 1000,
  to: 3000,
  step: 60,
  points: [
    { at: 1000, value: 10 },
    { at: 2000, value: null },
    { at: 3000, value: 30 },
  ],
};

type TooltipWithFormatter = { formatter: (params: unknown) => string };
type AxisWithFormatter = { axisLabel: { formatter: (value: number) => string } };

describe('指标查询辅助函数', () => {
  it('按时间窗口选择聚合步长（最小 60 秒，桶数不超过 300）', () => {
    expect(computeStep(1000)).toBe(60);
    expect(computeStep(3_600_000)).toBe(60);
    expect(computeStep(24 * 3_600_000)).toBe(288);
    expect(computeStep(7 * 24 * 3_600_000)).toBe(2016);
  });

  it('最新值与统计跳过空值', () => {
    expect(latestValue(series)).toBe(30);
    expect(latestValue({ ...series, points: [{ at: 1, value: 5 }, { at: 2, value: null }] })).toBe(5);
    expect(latestValue(null)).toBeNull();
    expect(latestValue({ ...series, points: [] })).toBeNull();
    expect(seriesStats(series)).toEqual({ latest: 30, max: 30, avg: 20, count: 2 });
    expect(seriesStats(null)).toEqual({ latest: null, max: null, avg: null, count: 0 });
  });
});

describe('buildMetricOption', () => {
  it('折线数据保留空值（不补零），时间轴与 Tooltip 按站点时区显示', () => {
    const option = buildMetricOption(series, { title: 'CPU 使用率', unit: '%', timeZone: 'Asia/Shanghai' });
    const s = (option.series as Array<Record<string, unknown>>)[0];
    expect(s.type).toBe('line');
    expect(s.connectNulls).toBe(false);
    expect(s.data).toEqual([
      [1000, 10],
      [2000, null],
      [3000, 30],
    ]);
    expect((option.title as { text: string }).text).toBe('CPU 使用率');
    expect((option.yAxis as { name: string }).name).toBe('%');
    expect((option.xAxis as { type: string }).type).toBe('time');
    expect((option.xAxis as unknown as AxisWithFormatter).axisLabel.formatter(1000)).toBe('08:00');

    const formatter = (option.tooltip as TooltipWithFormatter).formatter;
    expect(formatter([{ value: [1000, 12.345] }])).toContain('1970-01-01 08:00:01');
    expect(formatter([{ value: [1000, 12.345] }])).toContain('12.35 %');
    expect(formatter([{ value: [2000, null] }])).toContain('—');
    expect(formatter([])).toBe('');
  });

  it('空序列返回空数据；可选阈值线以虚线显示', () => {
    const empty = buildMetricOption(null, { title: 'T' });
    expect((empty.series as Array<{ data: unknown[] }>)[0].data).toEqual([]);
    expect((empty.series as Array<{ markLine?: unknown }>)[0].markLine).toBeUndefined();

    const withThreshold = buildMetricOption(series, { title: 'T', unit: '%', threshold: 80 });
    const markLine = (withThreshold.series as Array<{ markLine?: { lineStyle: { type: string }; data: Array<{ yAxis: number }> } }>)[0].markLine;
    expect(markLine?.lineStyle.type).toBe('dashed');
    expect(markLine?.data).toEqual([{ yAxis: 80 }]);
  });
});
