import { describe, expect, it } from 'vitest';
import {
  formatBps,
  formatBytes,
  formatClock,
  formatDateTime,
  formatDuration,
  formatNumber,
  formatPercent,
  formatRelative,
  formatUptimeTicks,
} from './format';

describe('format 工具', () => {
  // UTC 06:05:09 = 北京时间 14:05:09
  const t = Date.UTC(2026, 0, 15, 6, 5, 9);

  it('按站点时区格式化日期时间，无效值返回占位符', () => {
    expect(formatDateTime(t, 'Asia/Shanghai')).toBe('2026-01-15 14:05:09');
    expect(formatDateTime(t, 'UTC')).toBe('2026-01-15 06:05:09');
    expect(formatDateTime(t)).toBe('2026-01-15 14:05:09');
    expect(formatDateTime(null)).toBe('—');
    expect(formatDateTime(undefined)).toBe('—');
    expect(formatDateTime(Number.NaN)).toBe('—');
  });

  it('只取时区内的时分', () => {
    expect(formatClock(t, 'Asia/Shanghai')).toBe('14:05');
    expect(formatClock(t, 'UTC')).toBe('06:05');
    expect(formatClock(null)).toBe('—');
  });

  it('相对时间按分钟 / 小时 / 天分档', () => {
    const now = 1_700_000_000_000;
    expect(formatRelative(now - 30_000, now)).toBe('刚刚');
    expect(formatRelative(now - 5 * 60_000, now)).toBe('5 分钟前');
    expect(formatRelative(now - 3 * 3_600_000, now)).toBe('3 小时前');
    expect(formatRelative(now - 2 * 86_400_000, now)).toBe('2 天前');
    expect(formatRelative(now + 10_000, now)).toBe('刚刚');
    expect(formatRelative(null, now)).toBe('—');
  });

  it('字节与速率使用 1024 / 1000 进制', () => {
    expect(formatBytes(0)).toBe('0 B');
    expect(formatBytes(1023)).toBe('1023 B');
    expect(formatBytes(1024)).toBe('1.0 KB');
    expect(formatBytes(5 * 1024 * 1024)).toBe('5.0 MB');
    expect(formatBytes(null)).toBe('—');
    expect(formatBps(999)).toBe('999 bps');
    expect(formatBps(1500)).toBe('1.5 Kbps');
    expect(formatBps(2_500_000)).toBe('2.5 Mbps');
    expect(formatBps(3_000_000_000)).toBe('3.0 Gbps');
    expect(formatBps(undefined)).toBe('—');
  });

  it('时长与 SNMP TimeTicks', () => {
    expect(formatDuration(45_000)).toBe('45 秒');
    expect(formatDuration(125 * 60_000)).toBe('2 小时 5 分钟');
    expect(formatDuration(26 * 3_600_000)).toBe('1 天 2 小时');
    expect(formatDuration(-1)).toBe('—');
    expect(formatDuration(null)).toBe('—');
    // 100 ticks = 1 秒；8,646,000 ticks = 86460 秒 = 24 小时 1 分钟
    expect(formatUptimeTicks(100 * 3600 * 24 + 100 * 60)).toBe('1 天 0 小时');
    expect(formatUptimeTicks(100 * 90)).toBe('1 分钟');
    expect(formatUptimeTicks(null)).toBe('—');
  });

  it('数值与百分比', () => {
    expect(formatNumber(3.14159, 2)).toBe('3.14');
    expect(formatNumber(42, 0)).toBe('42');
    expect(formatNumber(null)).toBe('—');
    expect(formatPercent(37.5)).toBe('37.5%');
    expect(formatPercent(null)).toBe('—');
  });
});
