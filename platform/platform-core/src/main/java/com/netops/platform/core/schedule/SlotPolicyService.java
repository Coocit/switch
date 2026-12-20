package com.netops.platform.core.schedule;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Objects;
import org.springframework.stereotype.Service;

/**
 * 档位计算：slot = f(站点时区, 本地时间, 交易日历, 交易时段策略)。
 *
 * <p>规则（见 05 详细设计 2.1 节）：
 * <ul>
 *   <li>夜间时段 [nightStart, 24:00) ∪ [00:00, nightEnd) → NIGHT；</li>
 *   <li>交易日 [tradingStart, tradingEnd) → TRADING；</li>
 *   <li>交易日 [tradingEnd, postCloseEnd) → POST_CLOSE；</li>
 *   <li>其余 → STANDARD。</li>
 * </ul>
 */
@Service
public class SlotPolicyService {

    public SlotDecision decide(Instant now, ZoneId zone, TradePolicy policy, TradeCalendar calendar, String calendarCode) {
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(zone, "zone");
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(calendar, "calendar");
        Objects.requireNonNull(calendarCode, "calendarCode");

        LocalDateTime local = LocalDateTime.ofInstant(now, zone);
        LocalDate date = local.toLocalDate();
        LocalTime time = local.toLocalTime();

        LocalTime nightStart = policy.nightStart();
        LocalTime nightEnd = policy.nightEnd();
        if (!time.isBefore(nightStart) || time.isBefore(nightEnd)) {
            // 夜间：22:00 之后为当天夜间；06:00 之前为跨零点后的夜间，切换点为当天 nightEnd
            LocalDate switchDate = time.isBefore(nightEnd) ? date : date.plusDays(1);
            Instant next = ZonedDateTime.of(switchDate, nightEnd, zone).toInstant();
            return new SlotDecision(TimeSlot.NIGHT, next, calendar.isTradingDay(calendarCode, date));
        }

        boolean tradingDay = calendar.isTradingDay(calendarCode, date);
        if (tradingDay) {
            if (time.isBefore(policy.tradingStart())) {
                return new SlotDecision(TimeSlot.STANDARD, at(date, policy.tradingStart(), zone), true);
            }
            if (time.isBefore(policy.tradingEnd())) {
                return new SlotDecision(TimeSlot.TRADING, at(date, policy.tradingEnd(), zone), true);
            }
            if (time.isBefore(policy.postCloseEnd())) {
                return new SlotDecision(TimeSlot.POST_CLOSE, at(date, policy.postCloseEnd(), zone), true);
            }
        }
        return new SlotDecision(TimeSlot.STANDARD, at(date, nightStart, zone), tradingDay);
    }

    private static Instant at(LocalDate date, LocalTime time, ZoneId zone) {
        return ZonedDateTime.of(date, time, zone).toInstant();
    }
}
