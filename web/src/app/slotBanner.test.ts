import { describe, expect, it } from 'vitest';
import type { SiteStatusView } from '../shared/api/types';
import { slotBannerInfo } from './SlotBanner';

function status(partial: Partial<SiteStatusView>): SiteStatusView {
  return {
    siteId: 's1',
    siteCode: 'SH-IDC-01',
    siteName: '上海自建机房',
    accessMode: 'direct',
    slot: 'STANDARD',
    slotLabel: '标准',
    protectedSlot: false,
    nextSwitchAt: Date.UTC(2026, 0, 15, 7, 30, 0),
    tradingDay: true,
    policyId: null,
    policyVersion: null,
    collectors: { total: 2, online: 1, lastHeartbeatAt: null, status: null },
    devices: { total: 10, online: 8, offline: 2 },
    tunnel: null,
    tunnelStatus: null,
    serverTime: Date.UTC(2026, 0, 15, 6, 0, 0),
    ...partial,
  };
}

describe('slotBannerInfo', () => {
  it('交易保护时段显示“交易保护中（至 15:00）”，使用维护蓝', () => {
    const info = slotBannerInfo(
      status({ slot: 'TRADING', slotLabel: '交易保护中', protectedSlot: true, nextSwitchAt: Date.UTC(2026, 0, 15, 7, 0, 0) }),
      'Asia/Shanghai',
    );
    expect(info?.label).toBe('交易保护中（至 15:00）');
    expect(info?.protectedSlot).toBe(true);
    expect(info?.color).toBe('#1565C0');
    expect(info?.detail).toContain('当前档位：交易保护中');
    expect(info?.detail).toContain('交易日');
    expect(info?.detail).toContain('采集器在线 1/2');
    expect(info?.detail).toContain('设备在线 8/10');
  });

  it('非保护时段显示档位与下次切换时间', () => {
    const info = slotBannerInfo(status({}), 'Asia/Shanghai');
    expect(info?.label).toBe('档位：标准（下次切换 15:30）');
    expect(info?.protectedSlot).toBe(false);
    expect(info?.color).toBe('#2E7D32');
  });

  it('非交易日与缺失状态', () => {
    const info = slotBannerInfo(status({ tradingDay: false, slot: 'NIGHT', slotLabel: '' }), 'Asia/Shanghai');
    expect(info?.detail).toContain('非交易日');
    expect(info?.label).toContain('夜间');
    expect(slotBannerInfo(null)).toBeNull();
    expect(slotBannerInfo(undefined)).toBeNull();
  });
});
