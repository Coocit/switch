package com.netops.platform.core.schedule;

/**
 * 交易时段档位（见 05 详细设计 2.1 节）。
 * <ul>
 *   <li>{@link #TRADING}：交易日交易时段，强保护，仅采集标量指标；</li>
 *   <li>{@link #POST_CLOSE}：交易日收盘后至 postCloseEnd，全量恢复；</li>
 *   <li>{@link #STANDARD}：其余白天时段（含休市日白天），全量采集；</li>
 *   <li>{@link #NIGHT}：夜间时段，全量采集。</li>
 * </ul>
 */
public enum TimeSlot {

    TRADING("交易时段（强保护）"),
    POST_CLOSE("收盘后时段"),
    STANDARD("标准时段"),
    NIGHT("夜间时段");

    private final String label;

    TimeSlot(String label) {
        this.label = label;
    }

    public String getLabel() {
        return label;
    }

    /** 是否处于交易强保护档位。 */
    public boolean isProtected() {
        return this == TRADING;
    }

    public static TimeSlot parse(String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("时段名称不能为空");
        }
        try {
            return TimeSlot.valueOf(text.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("未知的时段：" + text);
        }
    }
}
