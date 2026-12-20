// 格式化工具：时间（按站点时区）、相对时间、字节、时长、速率、SNMP TimeTicks。

const EMPTY = '—';

/** 按指定时区格式化日期时间：YYYY-MM-DD HH:mm:ss；无效值返回 “—”。 */
export function formatDateTime(ms: number | null | undefined, timeZone = 'Asia/Shanghai'): string {
  if (ms === null || ms === undefined || !Number.isFinite(ms)) {
    return EMPTY;
  }
  try {
    const parts = new Intl.DateTimeFormat('zh-CN', {
      timeZone,
      year: 'numeric',
      month: '2-digit',
      day: '2-digit',
      hour: '2-digit',
      minute: '2-digit',
      second: '2-digit',
      hourCycle: 'h23',
    }).formatToParts(new Date(ms));
    const get = (type: string) => parts.find((p) => p.type === type)?.value ?? '';
    return `${get('year')}-${get('month')}-${get('day')} ${get('hour')}:${get('minute')}:${get('second')}`;
  } catch {
    return new Date(ms).toISOString().replace('T', ' ').slice(0, 19);
  }
}

/** 只取时区内的时分：HH:mm（用于档位状态条的“至 15:00”）。 */
export function formatClock(ms: number | null | undefined, timeZone = 'Asia/Shanghai'): string {
  if (ms === null || ms === undefined || !Number.isFinite(ms)) {
    return EMPTY;
  }
  try {
    const parts = new Intl.DateTimeFormat('zh-CN', {
      timeZone,
      hour: '2-digit',
      minute: '2-digit',
      hourCycle: 'h23',
    }).formatToParts(new Date(ms));
    const get = (type: string) => parts.find((p) => p.type === type)?.value ?? '';
    return `${get('hour')}:${get('minute')}`;
  } catch {
    return new Date(ms).toISOString().slice(11, 16);
  }
}

/** 相对时间：刚刚 / N 分钟前 / N 小时前 / N 天前。 */
export function formatRelative(ms: number | null | undefined, now: number = Date.now()): string {
  if (ms === null || ms === undefined || !Number.isFinite(ms)) {
    return EMPTY;
  }
  const diff = now - ms;
  if (diff < 60_000) {
    return '刚刚';
  }
  if (diff < 3_600_000) {
    return `${Math.floor(diff / 60_000)} 分钟前`;
  }
  if (diff < 86_400_000) {
    return `${Math.floor(diff / 3_600_000)} 小时前`;
  }
  return `${Math.floor(diff / 86_400_000)} 天前`;
}

/** 字节数（1024 进制）。 */
export function formatBytes(bytes: number | null | undefined): string {
  if (bytes === null || bytes === undefined || !Number.isFinite(bytes)) {
    return EMPTY;
  }
  if (bytes < 1024) {
    return `${bytes} B`;
  }
  const units = ['KB', 'MB', 'GB', 'TB'];
  let value = bytes / 1024;
  let index = 0;
  while (value >= 1024 && index < units.length - 1) {
    value /= 1024;
    index += 1;
  }
  return `${value.toFixed(1)} ${units[index]}`;
}

/** 时长（毫秒）：N 秒 / N 分钟 / N 小时 M 分钟 / N 天 M 小时。 */
export function formatDuration(ms: number | null | undefined): string {
  if (ms === null || ms === undefined || !Number.isFinite(ms) || ms < 0) {
    return EMPTY;
  }
  const totalSec = Math.floor(ms / 1000);
  if (totalSec < 60) {
    return `${totalSec} 秒`;
  }
  const totalMin = Math.floor(totalSec / 60);
  if (totalMin < 60) {
    return `${totalMin} 分钟`;
  }
  const totalHour = Math.floor(totalMin / 60);
  if (totalHour < 24) {
    return `${totalHour} 小时 ${totalMin % 60} 分钟`;
  }
  return `${Math.floor(totalHour / 24)} 天 ${totalHour % 24} 小时`;
}

/** SNMP TimeTicks（1/100 秒）转时长文案。 */
export function formatUptimeTicks(ticks: number | null | undefined): string {
  if (ticks === null || ticks === undefined || !Number.isFinite(ticks) || ticks < 0) {
    return EMPTY;
  }
  return formatDuration(ticks * 10);
}

/** 速率（bps）：bps / Kbps / Mbps / Gbps。 */
export function formatBps(bps: number | null | undefined): string {
  if (bps === null || bps === undefined || !Number.isFinite(bps)) {
    return EMPTY;
  }
  if (bps < 1000) {
    return `${Math.round(bps)} bps`;
  }
  const units = ['Kbps', 'Mbps', 'Gbps', 'Tbps'];
  let value = bps / 1000;
  let index = 0;
  while (value >= 1000 && index < units.length - 1) {
    value /= 1000;
    index += 1;
  }
  return `${value.toFixed(1)} ${units[index]}`;
}

/** 数值保留 digits 位小数；无效值返回 “—”。 */
export function formatNumber(value: number | null | undefined, digits = 1): string {
  if (value === null || value === undefined || !Number.isFinite(value)) {
    return EMPTY;
  }
  return value.toFixed(digits);
}

/** 百分比。 */
export function formatPercent(value: number | null | undefined, digits = 1): string {
  const text = formatNumber(value, digits);
  return text === EMPTY ? EMPTY : `${text}%`;
}
