package com.netops.platform.core.alarm;

/**
 * 告警状态机（见 05 详细设计 3.1 节）：pending → active → acked → cleared，active / acked / pending 均可恢复为 recovered，
 * recovered 保留 24 小时后自动归档为 cleared。
 */
public enum AlarmState {

    /** 阈值首次命中，等待持续周期确认。 */
    PENDING,
    /** 已触发。 */
    ACTIVE,
    /** 已恢复，保留一段时间可查。 */
    RECOVERED,
    /** 人工确认。 */
    ACKED,
    /** 已清除（人工或自动归档）。 */
    CLEARED;

    /** 是否处于“未关闭”状态（同一去重键只能存在一条未关闭告警）。 */
    public boolean isOpen() {
        return this == PENDING || this == ACTIVE || this == ACKED;
    }

    /** 落库与接口使用的编码（小写，与 alarm_event.state 的 CHECK 约束一致）。 */
    public String code() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }

    public static AlarmState parse(String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("告警状态不能为空");
        }
        try {
            return AlarmState.valueOf(text.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("未知的告警状态：" + text);
        }
    }
}
