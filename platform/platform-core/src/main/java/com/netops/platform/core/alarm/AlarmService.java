package com.netops.platform.core.alarm;

import com.netops.platform.core.common.ApiException;
import com.netops.platform.core.common.Ids;
import com.netops.platform.core.common.PageResult;
import com.netops.platform.core.event.Event;
import com.netops.platform.core.event.EventBus;
import com.netops.platform.core.event.Topics;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 告警状态机服务（对 {@code alarm_event} 表的读写）。
 *
 * <p>规则（见 05 详细设计 3.1 / 3.2 节）：
 * <ul>
 *   <li>同一去重键（{@code dedup_key}）同时只允许一条未关闭（pending / active / acked）告警，重复触发合并计数；</li>
 *   <li>首次触发进入 pending，达到确认周期数后转 active 并发布 {@code alarm.raised}；确认周期为 1 时直接 active；</li>
 *   <li>恢复时转 recovered 并发布 {@code alarm.recovered}（pending 直接恢复不发布）；</li>
 *   <li>人工确认 active / pending → acked；清除可作用于任意未清除告警；recovered 超过保留时长自动归档为 cleared。</li>
 * </ul>
 * 本服务只负责状态与持久化，阈值判定、离线判定由调用方（MonitorService / 后续规则引擎）完成。
 */
@Service
public class AlarmService {

    private static final String COLS = "id, site_id, device_id, ha_group_id, rule_id, type, level, state, title, "
            + "first_at, last_at, recovered_at, acked_by, acked_at, acked_note, cleared_at, suppressed, count, dedup_key";

    private final JdbcTemplate jdbc;
    private final EventBus events;

    @Autowired
    public AlarmService(JdbcTemplate jdbc, EventBus events) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.events = Objects.requireNonNull(events, "events");
    }

    /**
     * 触发（或合并）一条告警。
     *
     * @param confirmCycles 需要的确认周期数（1 表示立即 active）
     * @return 触发或合并后的告警实例
     */
    public synchronized AlarmEvent raise(String siteId, String deviceId, String haGroupId, String type, String level,
                                         String title, String dedupKey, int confirmCycles, long now) {
        if (siteId == null || siteId.isBlank()) {
            throw new IllegalArgumentException("告警必须归属站点");
        }
        if (dedupKey == null || dedupKey.isBlank()) {
            throw new IllegalArgumentException("告警去重键不能为空");
        }
        if (type == null || type.isBlank()) {
            throw new IllegalArgumentException("告警类型不能为空");
        }
        int cycles = Math.max(1, confirmCycles);
        Optional<AlarmEvent> existing = findOpen(dedupKey);
        if (existing.isPresent()) {
            AlarmEvent open = existing.get();
            int count = open.count() + 1;
            boolean activate = AlarmState.PENDING.code().equals(open.state()) && count >= cycles;
            String newState = activate ? AlarmState.ACTIVE.code() : open.state();
            jdbc.update("UPDATE alarm_event SET count = ?, last_at = ?, state = ?, title = ?, level = ? WHERE id = ?",
                    count, now, newState, title == null ? open.title() : title,
                    level == null ? open.level() : level, open.id());
            AlarmEvent updated = findById(open.id()).orElseThrow();
            if (activate) {
                publishRaised(updated);
            }
            return updated;
        }

        String id = Ids.newId(Ids.ALARM);
        String state = cycles <= 1 ? AlarmState.ACTIVE.code() : AlarmState.PENDING.code();
        jdbc.update("INSERT INTO alarm_event (id, site_id, device_id, ha_group_id, rule_id, type, level, state, title, "
                        + "first_at, last_at, suppressed, count, dedup_key) VALUES (?, ?, ?, ?, NULL, ?, ?, ?, ?, ?, ?, 0, 1, ?)",
                id, siteId, deviceId, haGroupId, type, level, state, title, now, now, dedupKey);
        AlarmEvent created = findById(id).orElseThrow();
        if (AlarmState.ACTIVE.code().equals(state)) {
            publishRaised(created);
        }
        return created;
    }

    /** 按去重键恢复告警；没有未关闭的告警时返回空。 */
    public synchronized Optional<AlarmEvent> recover(String dedupKey, long now) {
        Optional<AlarmEvent> existing = findOpen(dedupKey);
        if (existing.isEmpty()) {
            return Optional.empty();
        }
        AlarmEvent open = existing.get();
        jdbc.update("UPDATE alarm_event SET state = ?, recovered_at = ?, last_at = ? WHERE id = ?",
                AlarmState.RECOVERED.code(), now, now, open.id());
        AlarmEvent updated = findById(open.id()).orElseThrow();
        if (!AlarmState.PENDING.code().equals(open.state())) {
            publishRecovered(updated);
        }
        return Optional.of(updated);
    }

    /** 人工确认：pending / active → acked；已确认时幂等返回；已恢复或已清除时返回 409。 */
    public synchronized AlarmEvent ack(String alarmId, String userId, String note, long now) {
        AlarmEvent alarm = require(alarmId);
        AlarmState state = AlarmState.parse(alarm.state());
        if (state == AlarmState.ACKED) {
            return alarm;
        }
        if (state == AlarmState.RECOVERED || state == AlarmState.CLEARED) {
            throw ApiException.conflict("告警已恢复或已清除，无法确认");
        }
        jdbc.update("UPDATE alarm_event SET state = ?, acked_by = ?, acked_at = ?, acked_note = ? WHERE id = ?",
                AlarmState.ACKED.code(), userId, now, note, alarmId);
        return findById(alarmId).orElseThrow();
    }

    /** 清除告警：任意未清除状态 → cleared；已清除时幂等返回。 */
    public synchronized AlarmEvent clear(String alarmId, long now) {
        AlarmEvent alarm = require(alarmId);
        if (AlarmState.CLEARED.code().equals(alarm.state())) {
            return alarm;
        }
        jdbc.update("UPDATE alarm_event SET state = ?, cleared_at = ? WHERE id = ?",
                AlarmState.CLEARED.code(), now, alarmId);
        return findById(alarmId).orElseThrow();
    }

    /** 自动归档：recovered 且恢复时间早于 now - retainMs 的告警置为 cleared，返回归档条数。 */
    public synchronized int autoArchive(long now, long retainMs) {
        return jdbc.update("UPDATE alarm_event SET state = ?, cleared_at = ? WHERE state = ? AND recovered_at IS NOT NULL AND recovered_at < ?",
                AlarmState.CLEARED.code(), now, AlarmState.RECOVERED.code(), now - Math.max(0, retainMs));
    }

    public Optional<AlarmEvent> findById(String alarmId) {
        List<AlarmEvent> rows = jdbc.query("SELECT " + COLS + " FROM alarm_event WHERE id = ?", AlarmService::map, alarmId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /** 查询某去重键下未关闭的告警。 */
    public Optional<AlarmEvent> findOpen(String dedupKey) {
        List<AlarmEvent> rows = jdbc.query("SELECT " + COLS + " FROM alarm_event WHERE dedup_key = ? "
                + "AND state IN ('pending', 'active', 'acked') ORDER BY first_at DESC LIMIT 1", AlarmService::map, dedupKey);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /** 按条件分页查询（最近触发时间倒序）。 */
    public PageResult<AlarmEvent> list(AlarmFilter filter) {
        Objects.requireNonNull(filter, "filter");
        if (filter.siteIds() != null && filter.siteIds().isEmpty()) {
            return new PageResult<>(List.of(), 0, filter.page(), filter.size());
        }
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        List<Object> args = new ArrayList<>();
        if (filter.siteIds() != null) {
            where.append(" AND site_id IN (").append(placeholders(filter.siteIds().size())).append(")");
            args.addAll(filter.siteIds());
        }
        if (filter.state() != null) {
            if (AlarmFilter.OPEN.equals(filter.state())) {
                where.append(" AND state IN ('pending', 'active', 'acked')");
            } else {
                where.append(" AND state = ?");
                args.add(filter.state());
            }
        }
        if (filter.level() != null) {
            where.append(" AND level = ?");
            args.add(filter.level());
        }
        if (filter.deviceId() != null) {
            where.append(" AND device_id = ?");
            args.add(filter.deviceId());
        }
        if (filter.type() != null) {
            where.append(" AND type = ?");
            args.add(filter.type());
        }
        if (filter.fromAt() != null) {
            where.append(" AND last_at >= ?");
            args.add(filter.fromAt());
        }
        if (filter.toAt() != null) {
            where.append(" AND last_at <= ?");
            args.add(filter.toAt());
        }

        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM alarm_event" + where, Long.class, args.toArray());
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(filter.size());
        pageArgs.add((long) (filter.page() - 1) * filter.size());
        List<AlarmEvent> items = jdbc.query("SELECT " + COLS + " FROM alarm_event" + where
                        + " ORDER BY last_at DESC, id DESC LIMIT ? OFFSET ?",
                AlarmService::map, pageArgs.toArray());
        return new PageResult<>(items, total == null ? 0 : total, filter.page(), filter.size());
    }

    private AlarmEvent require(String alarmId) {
        return findById(alarmId).orElseThrow(() -> ApiException.notFound("告警不存在：" + alarmId));
    }

    private void publishRaised(AlarmEvent alarm) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("alarmId", alarm.id());
        payload.put("level", alarm.level());
        payload.put("deviceId", alarm.deviceId());
        payload.put("type", alarm.type());
        payload.put("title", alarm.title());
        events.publish(Event.of(Topics.ALARM_RAISED, alarm.siteId(), alarm.lastAt(), payload));
    }

    private void publishRecovered(AlarmEvent alarm) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("alarmId", alarm.id());
        payload.put("deviceId", alarm.deviceId());
        payload.put("type", alarm.type());
        events.publish(Event.of(Topics.ALARM_RECOVERED, alarm.siteId(), alarm.recoveredAt() == null ? alarm.lastAt() : alarm.recoveredAt(), payload));
    }

    private static String placeholders(int n) {
        return String.join(", ", java.util.Collections.nCopies(n, "?"));
    }

    private static AlarmEvent map(ResultSet rs, int rowNum) throws SQLException {
        return new AlarmEvent(
                rs.getString("id"),
                rs.getString("site_id"),
                rs.getString("device_id"),
                rs.getString("ha_group_id"),
                rs.getString("rule_id"),
                rs.getString("type"),
                rs.getString("level"),
                rs.getString("state"),
                rs.getString("title"),
                rs.getLong("first_at"),
                rs.getLong("last_at"),
                nullableLong(rs, "recovered_at"),
                rs.getString("acked_by"),
                nullableLong(rs, "acked_at"),
                rs.getString("acked_note"),
                nullableLong(rs, "cleared_at"),
                rs.getInt("suppressed") != 0,
                rs.getInt("count"),
                rs.getString("dedup_key"));
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long v = rs.getLong(column);
        return rs.wasNull() ? null : v;
    }
}
