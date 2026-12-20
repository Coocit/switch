import { describe, expect, it } from 'vitest';
import type { AlarmEvent } from '../../shared/api/types';
import { buildAlarmTimeline } from './timeline';

function alarm(partial: Partial<AlarmEvent>): AlarmEvent {
  return {
    id: 'a1',
    siteId: 's1',
    deviceId: 'd1',
    haGroupId: null,
    ruleId: null,
    type: 'device_offline',
    level: 'P1',
    state: 'active',
    title: '设备离线',
    firstAt: 1000,
    lastAt: 2000,
    recoveredAt: null,
    ackedBy: null,
    ackedAt: null,
    ackedNote: null,
    clearedAt: null,
    suppressed: false,
    count: 3,
    dedupKey: null,
    ...partial,
  };
}

describe('buildAlarmTimeline', () => {
  it('活跃告警仅触发步骤完成', () => {
    const steps = buildAlarmTimeline(alarm({}));
    expect(steps.map((s) => s.key)).toEqual(['trigger', 'ack', 'recover', 'clear']);
    expect(steps.map((s) => s.done)).toEqual([true, false, false, false]);
    expect(steps[1].description).toBe('尚未确认');
    expect(steps[2].description).toBe('尚未恢复');
  });

  it('已确认并恢复的告警包含确认人与说明', () => {
    const steps = buildAlarmTimeline(
      alarm({ state: 'recovered', ackedBy: 'u-admin', ackedAt: 1500, ackedNote: '正在排查', recoveredAt: 1800 }),
    );
    expect(steps[1]).toMatchObject({ done: true, at: 1500, description: 'u-admin 确认：正在排查' });
    expect(steps[2]).toMatchObject({ done: true, at: 1800, description: '条件恢复正常' });
    expect(steps[3].done).toBe(false);
  });

  it('已清除的告警全部步骤完成', () => {
    const steps = buildAlarmTimeline(alarm({ state: 'cleared', ackedAt: 1500, ackedBy: 'u', recoveredAt: 1800, clearedAt: 2500 }));
    expect(steps.every((s) => s.done)).toBe(true);
    expect(steps[3]).toMatchObject({ at: 2500, description: '已清除归档' });
  });
});
