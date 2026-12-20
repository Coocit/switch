package com.netops.platform.core.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class SlotPolicyServiceTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private final SlotPolicyService service = new SlotPolicyService();
    private final TradePolicy policy = TradePolicy.defaults();
    /** 无显式记录的日历：按周末规则。 */
    private final TradeCalendar weekdayCalendar = (code, date) -> Optional.empty();

    private Instant at(String isoLocal) {
        return LocalDateTime.parse(isoLocal).atZone(SHANGHAI).toInstant();
    }

    private SlotDecision decide(String isoLocal) {
        return service.decide(at(isoLocal), SHANGHAI, policy, weekdayCalendar, "CN-A");
    }

    @Test
    void tradingDayBoundaries() {
        // 2025-03-03 为周一
        SlotDecision beforeOpen = decide("2025-03-03T08:59:59");
        assertEquals(TimeSlot.STANDARD, beforeOpen.slot());
        assertEquals(at("2025-03-03T09:00:00"), beforeOpen.nextSwitchAt());
        assertTrue(beforeOpen.tradingDay());

        SlotDecision open = decide("2025-03-03T09:00:00");
        assertEquals(TimeSlot.TRADING, open.slot());
        assertEquals(at("2025-03-03T15:00:00"), open.nextSwitchAt());
        assertTrue(open.slot().isProtected());

        SlotDecision lastTradingSecond = decide("2025-03-03T14:59:59");
        assertEquals(TimeSlot.TRADING, lastTradingSecond.slot());

        SlotDecision close = decide("2025-03-03T15:00:00");
        assertEquals(TimeSlot.POST_CLOSE, close.slot());
        assertEquals(at("2025-03-03T15:30:00"), close.nextSwitchAt());

        SlotDecision afterClose = decide("2025-03-03T15:30:00");
        assertEquals(TimeSlot.STANDARD, afterClose.slot());
        assertEquals(at("2025-03-03T22:00:00"), afterClose.nextSwitchAt());

        SlotDecision evening = decide("2025-03-03T21:59:59");
        assertEquals(TimeSlot.STANDARD, evening.slot());
        assertEquals(at("2025-03-03T22:00:00"), evening.nextSwitchAt());
    }

    @Test
    void nightSlotCrossesMidnight() {
        SlotDecision nightStart = decide("2025-03-03T22:00:00");
        assertEquals(TimeSlot.NIGHT, nightStart.slot());
        assertEquals(at("2025-03-04T06:00:00"), nightStart.nextSwitchAt());

        SlotDecision midnight = decide("2025-03-04T00:00:00");
        assertEquals(TimeSlot.NIGHT, midnight.slot());
        assertEquals(at("2025-03-04T06:00:00"), midnight.nextSwitchAt());

        SlotDecision beforeDawn = decide("2025-03-04T05:59:59");
        assertEquals(TimeSlot.NIGHT, beforeDawn.slot());
        assertEquals(at("2025-03-04T06:00:00"), beforeDawn.nextSwitchAt());

        SlotDecision dawn = decide("2025-03-04T06:00:00");
        assertEquals(TimeSlot.STANDARD, dawn.slot());
        assertEquals(at("2025-03-04T09:00:00"), dawn.nextSwitchAt());
        assertTrue(dawn.tradingDay());
    }

    @Test
    void weekendIsNotTradingDay() {
        // 2025-03-08 周六
        SlotDecision sat = decide("2025-03-08T10:00:00");
        assertEquals(TimeSlot.STANDARD, sat.slot());
        assertFalse(sat.tradingDay());
        assertEquals(at("2025-03-08T22:00:00"), sat.nextSwitchAt());

        // 周日凌晨 05:00 仍为夜间，06:00 切换到标准时段
        SlotDecision sunDawn = decide("2025-03-09T05:00:00");
        assertEquals(TimeSlot.NIGHT, sunDawn.slot());
        assertFalse(sunDawn.tradingDay());
        assertEquals(at("2025-03-09T06:00:00"), sunDawn.nextSwitchAt());

        SlotDecision satNight = decide("2025-03-08T22:30:00");
        assertEquals(TimeSlot.NIGHT, satNight.slot());
        assertEquals(at("2025-03-09T06:00:00"), satNight.nextSwitchAt());
    }

    @Test
    void explicitHolidayAndMakeupTradingDayOverrideWeekendRule() {
        LocalDate holidayDate = LocalDate.of(2025, 3, 3);
        TradeCalendar holiday = (code, date) -> date.equals(holidayDate) ? Optional.of(Boolean.FALSE) : Optional.empty();
        SlotDecision d = service.decide(at("2025-03-03T10:00:00"), SHANGHAI, policy, holiday, "CN-A");
        assertEquals(TimeSlot.STANDARD, d.slot());
        assertFalse(d.tradingDay());
        assertEquals(at("2025-03-03T22:00:00"), d.nextSwitchAt());

        LocalDate makeupDate = LocalDate.of(2025, 3, 8);
        TradeCalendar makeup = (code, date) -> date.equals(makeupDate) ? Optional.of(Boolean.TRUE) : Optional.empty();
        SlotDecision m = service.decide(at("2025-03-08T10:00:00"), SHANGHAI, policy, makeup, "CN-A");
        assertEquals(TimeSlot.TRADING, m.slot());
        assertTrue(m.tradingDay());
        assertEquals(at("2025-03-08T15:00:00"), m.nextSwitchAt());
    }

    @Test
    void usesSiteTimeZoneNotUtc() {
        // 2025-03-03T02:00Z = 上海 10:00（交易时段），UTC 时区的站点此时为 02:00（夜间）
        Instant instant = Instant.parse("2025-03-03T02:00:00Z");
        assertEquals(TimeSlot.TRADING, service.decide(instant, SHANGHAI, policy, weekdayCalendar, "CN-A").slot());
        assertEquals(TimeSlot.NIGHT, service.decide(instant, ZoneId.of("UTC"), policy, weekdayCalendar, "CN-A").slot());
    }

    @Test
    void tradePolicyValidatesTimeOrdering() {
        assertThrows(IllegalArgumentException.class, () -> new TradePolicy("bad", "错序",
                LocalTime.of(15, 0), LocalTime.of(9, 0), LocalTime.of(15, 30),
                LocalTime.of(22, 0), LocalTime.of(6, 0), true, null));
        assertThrows(IllegalArgumentException.class, () -> new TradePolicy("bad2", "夜间过长",
                LocalTime.of(9, 0), LocalTime.of(15, 0), LocalTime.of(15, 30),
                LocalTime.of(22, 0), LocalTime.of(10, 0), true, null));
        assertThrows(IllegalArgumentException.class, () -> new TradePolicy("bad3", "夜间起点早于收盘后终点",
                LocalTime.of(9, 0), LocalTime.of(15, 0), LocalTime.of(15, 30),
                LocalTime.of(15, 0), LocalTime.of(6, 0), true, null));
        assertThrows(IllegalArgumentException.class, () -> TradePolicy.parseTime("25:00", "tradingStart"));
        assertEquals(LocalTime.of(9, 0), TradePolicy.parseTime("09:00", "tradingStart"));
    }

    @Test
    void slotParamsDefaultsAndJsonOverride() {
        SlotParams d = SlotParams.defaults();
        assertEquals(120, d.intervalFor(TimeSlot.TRADING, true));
        assertEquals(300, d.intervalFor(TimeSlot.TRADING, false));
        assertEquals(60, d.intervalFor(TimeSlot.STANDARD, false));
        assertEquals(4, d.maxConcurrentDevices(TimeSlot.TRADING));
        assertEquals(0, d.maxConcurrentDevices(TimeSlot.STANDARD));
        assertEquals(200, d.minRequestIntervalMs(TimeSlot.TRADING));
        assertEquals(0, d.minRequestIntervalMs(TimeSlot.STANDARD));
        assertFalse(d.allowFullWalk(TimeSlot.TRADING));
        assertTrue(d.allowFullWalk(TimeSlot.STANDARD));

        // 部分字段覆盖，缺失字段回退默认值
        SlotParams custom = SlotParams.fromJson(
                "{\"trading\":{\"criticalIntervalSec\":90,\"allowFullWalk\":true},\"night\":{\"intervalSec\":30}}");
        assertEquals(90, custom.intervalFor(TimeSlot.TRADING, true));
        assertEquals(300, custom.intervalFor(TimeSlot.TRADING, false));
        assertEquals(30, custom.intervalFor(TimeSlot.NIGHT, false));
        assertEquals(60, custom.intervalFor(TimeSlot.STANDARD, false));
        // 交易时段整表采集恒为禁止，不受 JSON 中 allowFullWalk 影响
        assertFalse(custom.allowFullWalk(TimeSlot.TRADING));

        assertEquals(d, SlotParams.fromJson(null));
        assertEquals(d, SlotParams.fromJson("  "));
        assertEquals(d, SlotParams.fromJson("{}"));

        // 仓库中种子策略的 slot_params 必须与默认值一致
        String seed = "{\"trading\":{\"criticalIntervalSec\":120,\"normalIntervalSec\":300,\"maxConcurrentDevices\":4,"
                + "\"minRequestIntervalMs\":200},\"postClose\":{\"intervalSec\":60,\"allowFullWalk\":true},"
                + "\"standard\":{\"intervalSec\":60,\"allowFullWalk\":true},\"night\":{\"intervalSec\":60,\"allowFullWalk\":true}}";
        assertEquals(d, SlotParams.fromJson(seed));
    }

    @Test
    void slotParamsRejectsInvalidJsonAndValues() {
        assertThrows(IllegalArgumentException.class, () -> SlotParams.fromJson("{not json"));
        assertThrows(IllegalArgumentException.class, () -> SlotParams.fromJson("[1,2]"));
        assertThrows(IllegalArgumentException.class, () -> SlotParams.fromJson("{\"standard\":{\"intervalSec\":0}}"));
        assertThrows(IllegalArgumentException.class, () -> SlotParams.fromJson("{\"trading\":{\"criticalIntervalSec\":\"fast\"}}"));
        assertThrows(IllegalArgumentException.class, () -> SlotParams.fromJson("{\"standard\":{\"allowFullWalk\":\"yes\"}}"));
        // 未知字段（如拼写错误的档位名）被忽略，对应档位保持默认值
        assertEquals(60, SlotParams.fromJson("{\"standrad\":{\"intervalSec\":10}}").intervalFor(TimeSlot.STANDARD, false));
    }
}
