// 顶栏档位状态条（08 §1 原则 3：交易时段可见）：显示当前档位与下一次切换时间，交易保护时段使用蓝色强调。

import { Tooltip } from 'antd';
import type { SiteStatusView } from '../shared/api/types';
import { StatusBadge } from '../shared/components/StatusBadge';
import { formatClock } from '../shared/utils/format';
import { SEMANTIC_COLORS, slotMeta } from '../shared/utils/status';

export interface SlotBannerInfo {
  label: string;
  color: string;
  detail: string;
  protectedSlot: boolean;
}

/** 纯函数：根据站点状态生成状态条文案（便于测试）。 */
export function slotBannerInfo(status: SiteStatusView | null | undefined, timeZone = 'Asia/Shanghai'): SlotBannerInfo | null {
  if (!status) {
    return null;
  }
  const meta = slotMeta(status.slot);
  const slotLabel = status.slotLabel || meta.label;
  const until = formatClock(status.nextSwitchAt, timeZone);
  const detail = [
    `当前档位：${slotLabel}`,
    `下次切换：${until}`,
    status.tradingDay ? '交易日' : '非交易日',
    `采集器在线 ${status.collectors.online}/${status.collectors.total}`,
    `设备在线 ${status.devices.online}/${status.devices.total}`,
  ].join('；');
  if (status.protectedSlot) {
    return { label: `${slotLabel}（至 ${until}）`, color: SEMANTIC_COLORS.maintenance, detail, protectedSlot: true };
  }
  return { label: `档位：${slotLabel}（下次切换 ${until}）`, color: meta.color, detail, protectedSlot: false };
}

export function SlotBanner({ status, timeZone }: { status: SiteStatusView | null | undefined; timeZone?: string }) {
  const info = slotBannerInfo(status, timeZone);
  if (!info) {
    return null;
  }
  return (
    <Tooltip title={info.detail}>
      <span data-testid="slot-banner" data-protected={info.protectedSlot ? 'true' : 'false'}>
        <StatusBadge label={info.label} color={info.color} pill />
      </span>
    </Tooltip>
  );
}
