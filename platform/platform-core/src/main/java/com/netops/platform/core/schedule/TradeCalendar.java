package com.netops.platform.core.schedule;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.Optional;

/**
 * 交易日历：按市场（如 CN-A）与日期判断是否开市。
 * 无记录时按周末规则处理（周六、周日休市，其余开市），与 07 数据库设计一致。
 */
public interface TradeCalendar {

    /** 查询显式记录；无记录返回 {@link Optional#empty()}。 */
    Optional<Boolean> lookup(String calendarCode, LocalDate date);

    /** 是否交易日：有显式记录以记录为准，否则按周末规则。 */
    default boolean isTradingDay(String calendarCode, LocalDate date) {
        return lookup(calendarCode, date).orElseGet(() -> defaultOpen(date));
    }

    /** 无记录时的默认规则：周一至周五开市，周六、周日休市。 */
    static boolean defaultOpen(LocalDate date) {
        DayOfWeek d = date.getDayOfWeek();
        return d != DayOfWeek.SATURDAY && d != DayOfWeek.SUNDAY;
    }
}
