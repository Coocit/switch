// 指标曲线（08 §4.2 图表规范）：折线、时间轴按站点时区、空值断线不补零、阈值线虚线、Tooltip 带时间 / 值 / 单位。

import { useMemo } from 'react';
import type { EChartsOption } from 'echarts';
import type { MetricSeriesView } from '../../shared/api/types';
import { EChart } from '../../shared/components/EChart';
import { formatDateTime, formatNumber } from '../../shared/utils/format';
import { CHART_COLORS } from '../../shared/utils/status';

export interface MetricOptionInput {
  title: string;
  unit?: string;
  timeZone?: string;
  color?: string;
  showTitle?: boolean;
  /** 可选阈值线（虚线显示）。 */
  threshold?: number;
}

/** 纯函数：把指标序列转换为 ECharts 折线图配置。 */
export function buildMetricOption(series: MetricSeriesView | null, input: MetricOptionInput): EChartsOption {
  const { title, unit = '', timeZone = 'Asia/Shanghai', color = CHART_COLORS[0], showTitle = true, threshold } = input;
  const data: Array<[number, number | null]> = (series?.points ?? []).map((p) => [p.at, p.value]);
  return {
    color: [color],
    title: showTitle ? { text: title, left: 8, top: 4, textStyle: { fontSize: 13, fontWeight: 500 } } : undefined,
    grid: { left: 52, right: 20, top: showTitle ? 36 : 12, bottom: 28 },
    tooltip: {
      trigger: 'axis',
      formatter: (params: unknown) => {
        const list = Array.isArray(params) ? params : [params];
        const first = list[0] as { value?: [number, number | null] } | undefined;
        const value = first?.value;
        if (!Array.isArray(value)) {
          return '';
        }
        const raw = value[1];
        const text = raw === null || raw === undefined ? '—' : `${formatNumber(raw, 2)}${unit ? ` ${unit}` : ''}`;
        return `${formatDateTime(value[0], timeZone)}<br/>${title}：${text}`;
      },
    },
    xAxis: {
      type: 'time',
      axisLabel: {
        formatter: (value: number) => formatDateTime(value, timeZone).slice(11, 16),
        hideOverlap: true,
      },
      splitLine: { show: false },
    },
    yAxis: {
      type: 'value',
      name: unit,
      scale: true,
      axisLabel: { formatter: (value: number) => formatNumber(value, 1) },
      splitLine: { lineStyle: { type: 'dashed' } },
    },
    series: [
      {
        name: title,
        type: 'line',
        showSymbol: false,
        connectNulls: false,
        data,
        lineStyle: { width: 2 },
        areaStyle: { opacity: 0.06 },
        ...(threshold === undefined
          ? {}
          : {
              markLine: {
                silent: true,
                symbol: 'none',
                lineStyle: { type: 'dashed' as const, color: CHART_COLORS[3] },
                label: { formatter: `阈值 ${threshold}${unit}` },
                data: [{ yAxis: threshold }],
              },
            }),
      },
    ],
  };
}

export interface MetricChartProps extends MetricOptionInput {
  series: MetricSeriesView | null | undefined;
  height?: number;
  loading?: boolean;
}

export function MetricChart({ series, height = 220, loading = false, ...rest }: MetricChartProps) {
  const option = useMemo(
    () => buildMetricOption(series ?? null, rest),
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [series, rest.title, rest.unit, rest.timeZone, rest.color, rest.showTitle, rest.threshold],
  );
  if (!loading && (!series || series.points.length === 0)) {
    return (
      <div className="page-center" style={{ minHeight: height }}>
        暂无数据
      </div>
    );
  }
  return <EChart option={option} height={height} ariaLabel={`${rest.title} 曲线`} />;
}
