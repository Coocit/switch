package com.netops.platform.core.schedule;

import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 基于 {@code trade_calendar} 表的交易日历服务（SQLite / PostgreSQL 通用 SQL）。
 * 年度休市安排由管理员导入或维护（如春节、国庆等），本服务不内置具体节假日数据。
 */
@Service
public class JdbcTradeCalendarService implements TradeCalendar {

    private final JdbcTemplate jdbc;

    public JdbcTradeCalendarService(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    }

    @Override
    public Optional<Boolean> lookup(String calendarCode, LocalDate date) {
        Objects.requireNonNull(calendarCode, "calendarCode");
        Objects.requireNonNull(date, "date");
        List<Integer> rows = jdbc.query(
                "SELECT is_open FROM trade_calendar WHERE market = ? AND trade_date = ?",
                (rs, i) -> rs.getInt(1), calendarCode, date.toString());
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0) != 0);
    }

    /** 新增或更新某一天的开关市记录。 */
    public void setDay(String calendarCode, LocalDate date, boolean open, String note) {
        Objects.requireNonNull(calendarCode, "calendarCode");
        Objects.requireNonNull(date, "date");
        jdbc.update("INSERT INTO trade_calendar (market, trade_date, is_open, note) VALUES (?, ?, ?, ?) "
                        + "ON CONFLICT (market, trade_date) DO UPDATE SET is_open = excluded.is_open, note = excluded.note",
                calendarCode, date.toString(), open ? 1 : 0, note);
    }

    /** 列出指定日期区间内的显式记录（按日期升序）。 */
    public List<CalendarDay> list(String calendarCode, LocalDate from, LocalDate to) {
        Objects.requireNonNull(calendarCode, "calendarCode");
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        return jdbc.query("SELECT market, trade_date, is_open, note FROM trade_calendar "
                        + "WHERE market = ? AND trade_date >= ? AND trade_date <= ? ORDER BY trade_date",
                (rs, i) -> new CalendarDay(rs.getString(1), LocalDate.parse(rs.getString(2)),
                        rs.getInt(3) != 0, rs.getString(4)),
                calendarCode, from.toString(), to.toString());
    }

    /** 交易日历记录。 */
    public record CalendarDay(String market, LocalDate date, boolean open, String note) {
    }
}
