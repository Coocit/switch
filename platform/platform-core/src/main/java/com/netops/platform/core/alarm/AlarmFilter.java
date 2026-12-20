package com.netops.platform.core.alarm;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 告警列表检索条件。
 *
 * @param siteIds  允许访问的站点集合；null 表示不限制（系统管理员），空集合表示无任何可见数据
 * @param state    状态：pending / active / recovered / acked / cleared，或 open（pending + active + acked）；null 不限
 * @param level    级别（P1–P4）；null 不限
 * @param deviceId 设备 ID；null 不限
 * @param type     告警类型；null 不限
 * @param fromAt   最近触发时间下界（含）；null 不限
 * @param toAt     最近触发时间上界（含）；null 不限
 * @param page     页码（从 1 起）
 * @param size     每页条数（1–200）
 */
public record AlarmFilter(Collection<String> siteIds, String state, String level, String deviceId, String type,
                          Long fromAt, Long toAt, int page, int size) {

    public static final String OPEN = "open";
    public static final Set<String> STATES = Set.of("pending", "active", "recovered", "acked", "cleared");
    public static final int MAX_SIZE = 200;

    public AlarmFilter {
        siteIds = siteIds == null ? null : List.copyOf(siteIds.stream().filter(Objects::nonNull).toList());
        state = blankToNull(state);
        if (state != null) {
            state = state.toLowerCase();
            if (!STATES.contains(state) && !OPEN.equals(state)) {
                throw new IllegalArgumentException("告警状态参数无效：" + state);
            }
        }
        level = blankToNull(level);
        deviceId = blankToNull(deviceId);
        type = blankToNull(type);
        page = Math.max(page, 1);
        size = Math.min(Math.max(size, 1), MAX_SIZE);
        if (fromAt != null && toAt != null && fromAt > toAt) {
            throw new IllegalArgumentException("时间范围无效：fromAt 不能晚于 toAt");
        }
    }

    /** 未指定任何过滤条件的默认分页查询。 */
    public static AlarmFilter defaults() {
        return new AlarmFilter(null, null, null, null, null, null, null, 1, 20);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
