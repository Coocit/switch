package com.netops.platform.core.schedule;

import java.time.Instant;

/**
 * 某站点在某一时刻的档位判定结果。
 *
 * @param slot         当前档位
 * @param nextSwitchAt 下一次档位切换时刻（UTC）
 * @param tradingDay   判定时刻所在自然日是否为交易日
 */
public record SlotDecision(TimeSlot slot, Instant nextSwitchAt, boolean tradingDay) {
}
