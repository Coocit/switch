package com.netops.platform.core.schedule;

import java.time.LocalTime;
import java.util.Objects;

/**
 * 交易时段策略（对应 {@code trade_policy} 表）。
 * 时间均为站点本地时间；约束：nightEnd ≤ tradingStart < tradingEnd < postCloseEnd ≤ nightStart。
 */
public record TradePolicy(String id, String name, LocalTime tradingStart, LocalTime tradingEnd,
                          LocalTime postCloseEnd, LocalTime nightStart, LocalTime nightEnd,
                          boolean enabled, SlotParams slotParams) {

    public TradePolicy {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(tradingStart, "tradingStart");
        Objects.requireNonNull(tradingEnd, "tradingEnd");
        Objects.requireNonNull(postCloseEnd, "postCloseEnd");
        Objects.requireNonNull(nightStart, "nightStart");
        Objects.requireNonNull(nightEnd, "nightEnd");
        slotParams = slotParams == null ? SlotParams.defaults() : slotParams;
        if (!tradingStart.isBefore(tradingEnd) || !tradingEnd.isBefore(postCloseEnd)) {
            throw new IllegalArgumentException("交易时段策略 " + id + " 时间无效：要求 tradingStart < tradingEnd < postCloseEnd");
        }
        if (nightEnd.isAfter(tradingStart)) {
            throw new IllegalArgumentException("交易时段策略 " + id + " 时间无效：nightEnd 不得晚于 tradingStart");
        }
        if (nightStart.isBefore(postCloseEnd)) {
            throw new IllegalArgumentException("交易时段策略 " + id + " 时间无效：nightStart 不得早于 postCloseEnd");
        }
        if (!nightEnd.isBefore(nightStart)) {
            throw new IllegalArgumentException("交易时段策略 " + id + " 时间无效：nightEnd 必须早于 nightStart");
        }
    }

    /** 默认策略：09:00–15:00 交易，15:00–15:30 收盘后，22:00–06:00 夜间。 */
    public static TradePolicy defaults() {
        return new TradePolicy("default", "默认交易时段策略",
                LocalTime.of(9, 0), LocalTime.of(15, 0), LocalTime.of(15, 30),
                LocalTime.of(22, 0), LocalTime.of(6, 0), true, SlotParams.defaults());
    }

    /** 解析 HH:mm 或 HH:mm:ss 格式的时间文本。 */
    public static LocalTime parseTime(String text, String field) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException(field + " 不能为空");
        }
        try {
            return LocalTime.parse(text.trim());
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(field + " 时间格式无效（应为 HH:mm）：" + text);
        }
    }
}
