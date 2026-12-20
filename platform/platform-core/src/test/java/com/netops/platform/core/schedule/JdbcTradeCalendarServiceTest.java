package com.netops.platform.core.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

class JdbcTradeCalendarServiceTest {

    private SingleConnectionDataSource ds;
    private JdbcTemplate jdbc;
    private JdbcTradeCalendarService service;

    @BeforeEach
    void setUp() {
        // 单连接内存库：suppressClose=true 保证连接不关闭、库不丢失
        ds = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE trade_calendar (market TEXT NOT NULL, trade_date TEXT NOT NULL, "
                + "is_open INTEGER NOT NULL, note TEXT, PRIMARY KEY (market, trade_date))");
        service = new JdbcTradeCalendarService(jdbc);
    }

    @AfterEach
    void tearDown() {
        ds.destroy();
    }

    @Test
    void missingRecordFallsBackToWeekendRule() {
        assertEquals(Optional.empty(), service.lookup("CN-A", LocalDate.of(2025, 3, 3)));
        // 周一开市、周六休市
        assertTrue(service.isTradingDay("CN-A", LocalDate.of(2025, 3, 3)));
        assertFalse(service.isTradingDay("CN-A", LocalDate.of(2025, 3, 8)));
        assertFalse(service.isTradingDay("CN-A", LocalDate.of(2025, 3, 9)));
        assertTrue(service.isTradingDay("CN-A", LocalDate.of(2025, 3, 7)));
    }

    @Test
    void setDayInsertsThenUpdates() {
        LocalDate holiday = LocalDate.of(2025, 10, 1);
        service.setDay("CN-A", holiday, false, "国庆节");
        assertEquals(Optional.of(false), service.lookup("CN-A", holiday));
        assertFalse(service.isTradingDay("CN-A", holiday));

        // 同一日期再次写入为更新（幂等 upsert），不产生重复行
        service.setDay("CN-A", holiday, true, "调休");
        assertEquals(Optional.of(true), service.lookup("CN-A", holiday));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM trade_calendar WHERE market='CN-A'", Integer.class));

        // 不同市场互不影响
        service.setDay("CN-H", holiday, false, "港股休市");
        assertEquals(Optional.of(true), service.lookup("CN-A", holiday));
        assertEquals(Optional.of(false), service.lookup("CN-H", holiday));
    }

    @Test
    void listsRecordsWithinRangeInDateOrder() {
        service.setDay("CN-A", LocalDate.of(2025, 10, 3), false, "国庆节");
        service.setDay("CN-A", LocalDate.of(2025, 10, 1), false, "国庆节");
        service.setDay("CN-A", LocalDate.of(2025, 10, 2), false, "国庆节");
        service.setDay("CN-A", LocalDate.of(2025, 10, 9), true, "调休");
        service.setDay("CN-H", LocalDate.of(2025, 10, 1), false, "港股");

        List<JdbcTradeCalendarService.CalendarDay> days = service.list("CN-A", LocalDate.of(2025, 10, 1), LocalDate.of(2025, 10, 5));
        assertEquals(3, days.size());
        assertEquals(LocalDate.of(2025, 10, 1), days.get(0).date());
        assertEquals(LocalDate.of(2025, 10, 3), days.get(2).date());
        assertFalse(days.get(0).open());
        assertEquals("国庆节", days.get(0).note());

        List<JdbcTradeCalendarService.CalendarDay> rest = service.list("CN-A", LocalDate.of(2025, 10, 4), LocalDate.of(2025, 10, 31));
        assertEquals(1, rest.size());
        assertTrue(rest.get(0).open());
    }
}
