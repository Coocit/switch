import { describe, expect, it } from 'vitest';
import {
  accessModeMeta,
  alarmLevelMeta,
  alarmStateMeta,
  categoryMeta,
  collectorStatusMeta,
  deviceStatusMeta,
  haRoleMeta,
  permissionLabel,
  SEMANTIC_COLORS,
  slotMeta,
} from './status';

describe('状态语义映射（颜色 + 文字双编码）', () => {
  it('设备状态', () => {
    expect(deviceStatusMeta('online')).toEqual({ label: '在线', color: SEMANTIC_COLORS.ok });
    expect(deviceStatusMeta('offline')).toEqual({ label: '离线', color: SEMANTIC_COLORS.offline });
    expect(deviceStatusMeta('maintenance')).toEqual({ label: '维护', color: SEMANTIC_COLORS.maintenance });
    expect(deviceStatusMeta(null)).toEqual({ label: '未知', color: SEMANTIC_COLORS.offline });
  });

  it('告警级别与状态', () => {
    expect(alarmLevelMeta('p1')).toEqual({ label: 'P1 严重', color: SEMANTIC_COLORS.alarm });
    expect(alarmLevelMeta('P2')).toEqual({ label: 'P2 重要', color: SEMANTIC_COLORS.warning });
    expect(alarmLevelMeta('P3').label).toBe('P3 次要');
    expect(alarmLevelMeta('P4').label).toBe('P4 提示');
    expect(alarmLevelMeta('PX').label).toBe('PX');
    expect(alarmStateMeta('active').label).toBe('活跃');
    expect(alarmStateMeta('acked').label).toBe('已确认');
    expect(alarmStateMeta('recovered').label).toBe('已恢复');
    expect(alarmStateMeta('cleared').label).toBe('已清除');
    expect(alarmStateMeta('pending').label).toBe('待触发');
  });

  it('档位：仅 TRADING 为强保护', () => {
    expect(slotMeta('TRADING')).toMatchObject({ label: '交易保护中', protectedSlot: true, color: SEMANTIC_COLORS.maintenance });
    expect(slotMeta('POST_CLOSE')).toMatchObject({ label: '盘后恢复', protectedSlot: false });
    expect(slotMeta('STANDARD')).toMatchObject({ label: '标准', protectedSlot: false });
    expect(slotMeta('NIGHT')).toMatchObject({ label: '夜间', protectedSlot: false });
    expect(slotMeta('OTHER')).toMatchObject({ label: 'OTHER', protectedSlot: false });
  });

  it('接入模式、类别、HA 角色、采集器状态与权限文案', () => {
    expect(accessModeMeta('direct').label).toBe('direct');
    expect(accessModeMeta('ssh_tunnel').label).toBe('SSH 隧道');
    expect(categoryMeta('network').label).toBe('网络设备');
    expect(categoryMeta('host').label).toBe('主机');
    expect(haRoleMeta('primary')?.label).toBe('HA 主');
    expect(haRoleMeta('secondary')?.label).toBe('HA 备');
    expect(haRoleMeta(null)).toBeNull();
    expect(collectorStatusMeta('online').label).toBe('在线');
    expect(collectorStatusMeta('offline').label).toBe('离线');
    expect(permissionLabel('token:manage')).toBe('令牌管理（token:manage）');
    expect(permissionLabel('unknown:perm')).toBe('unknown:perm');
  });
});
