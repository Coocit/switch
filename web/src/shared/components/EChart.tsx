// ECharts 5 封装：SVG 渲染器（无需 canvas），随容器尺寸自适应，卸载时释放实例。

import { useEffect, useRef } from 'react';
import * as echarts from 'echarts';
import type { EChartsOption } from 'echarts';

export interface EChartProps {
  option: EChartsOption;
  height?: number;
  ariaLabel?: string;
  className?: string;
}

export function EChart({ option, height = 220, ariaLabel, className }: EChartProps) {
  const containerRef = useRef<HTMLDivElement | null>(null);
  const chartRef = useRef<echarts.ECharts | null>(null);

  useEffect(() => {
    const el = containerRef.current;
    if (!el) {
      return;
    }
    // jsdom 等无布局环境下 clientWidth 为 0，给一个兜底宽度保证仍可初始化
    const chart = echarts.init(el, undefined, {
      renderer: 'svg',
      width: el.clientWidth > 0 ? el.clientWidth : 600,
      height,
    });
    chartRef.current = chart;
    let observer: ResizeObserver | null = null;
    if (typeof ResizeObserver !== 'undefined') {
      observer = new ResizeObserver(() => {
        if (el.clientWidth > 0) {
          chart.resize();
        }
      });
      observer.observe(el);
    }
    return () => {
      observer?.disconnect();
      chart.dispose();
      chartRef.current = null;
    };
  }, [height]);

  useEffect(() => {
    chartRef.current?.setOption(option, true);
  }, [option]);

  return <div ref={containerRef} className={className} role="img" aria-label={ariaLabel} style={{ width: '100%', height }} />;
}
