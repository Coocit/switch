// 告警详情时间线（纯函数）：触发 → 确认 → 恢复 → 清除。

import type { AlarmEvent } from '../../shared/api/types';

export interface AlarmTimelineStep {
  key: 'trigger' | 'ack' | 'recover' | 'clear';
  title: string;
  at: number | null;
  description: string;
  done: boolean;
}

export function buildAlarmTimeline(alarm: AlarmEvent): AlarmTimelineStep[] {
  return [
    {
      key: 'trigger',
      title: '触发',
      at: alarm.firstAt,
      description: `首次触发（${alarm.type}）`,
      done: true,
    },
    {
      key: 'ack',
      title: '确认',
      at: alarm.ackedAt,
      description: alarm.ackedAt ? `${alarm.ackedBy ?? '—'} 确认${alarm.ackedNote ? `：${alarm.ackedNote}` : ''}` : '尚未确认',
      done: !!alarm.ackedAt,
    },
    {
      key: 'recover',
      title: '恢复',
      at: alarm.recoveredAt,
      description: alarm.recoveredAt ? '条件恢复正常' : '尚未恢复',
      done: !!alarm.recoveredAt,
    },
    {
      key: 'clear',
      title: '清除',
      at: alarm.clearedAt,
      description: alarm.clearedAt ? '已清除归档' : '尚未清除',
      done: !!alarm.clearedAt,
    },
  ];
}
