package com.netops.platform.core.monitor;

import com.netops.platform.core.alarm.AlarmService;
import com.netops.platform.core.event.Event;
import com.netops.platform.core.event.EventBus;
import com.netops.platform.core.event.Topics;
import com.netops.platform.core.schedule.PolicyRepository;
import com.netops.platform.core.schedule.SlotDecision;
import com.netops.platform.core.schedule.SlotPolicyService;
import com.netops.platform.core.schedule.TradeCalendar;
import com.netops.platform.core.schedule.TradePolicy;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 站点 / 设备状态监测：
 * <ul>
 *   <li>{@link #markOnline}：收到设备结果时更新在线状态，若此前离线则写上下线事件、推送 {@code device.status} 并恢复离线告警；</li>
 *   <li>{@link #detectOffline}：超过离线阈值（默认 90 秒）未收到结果即判定离线，写事件、推送 {@code device.status} 并产生“设备离线”告警；</li>
 *   <li>{@link #detectSlotChanges}：站点档位变化时推送 {@code site.slot}。</li>
 * </ul>
 * 离线判定由调度器周期调用（默认 5 秒一次），因此“停止上报 → 离线告警”的时延约为阈值 + 一个调度周期，满足 2 分钟内告警的要求。
 * HA 组备机（ha_role = secondary）不做直采，不参与离线判定与告警。
 */
@Service
public class MonitorService {

    private static final Logger log = LoggerFactory.getLogger(MonitorService.class);

    public static final String TYPE_DEVICE_OFFLINE = "device_offline";

    private final JdbcTemplate jdbc;
    private final EventBus events;
    private final AlarmService alarms;
    private final SlotPolicyService slotPolicy;
    private final TradeCalendar calendar;
    private final PolicyRepository policies;
    private final long offlineThresholdMs;
    private final long recoveredRetainMs;
    private final Map<String, String> lastSlots = new ConcurrentHashMap<>();

    @Autowired
    public MonitorService(JdbcTemplate jdbc, EventBus events, AlarmService alarms, SlotPolicyService slotPolicy,
                          TradeCalendar calendar, PolicyRepository policies,
                          @Value("${netops.offline-threshold-ms:90000}") long offlineThresholdMs,
                          @Value("${netops.alarm.recovered-retain-ms:86400000}") long recoveredRetainMs) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.events = Objects.requireNonNull(events, "events");
        this.alarms = Objects.requireNonNull(alarms, "alarms");
        this.slotPolicy = Objects.requireNonNull(slotPolicy, "slotPolicy");
        this.calendar = Objects.requireNonNull(calendar, "calendar");
        this.policies = Objects.requireNonNull(policies, "policies");
        this.offlineThresholdMs = Math.max(1, offlineThresholdMs);
        this.recoveredRetainMs = Math.max(0, recoveredRetainMs);
    }

    /** 离线告警去重键：HA 组成员按 HA 组去重（组内只报一条），普通设备按设备去重。 */
    public static String offlineDedupKey(String deviceId, String haGroupId) {
        return haGroupId != null && !haGroupId.isBlank() ? "device_offline:hg:" + haGroupId : "device_offline:" + deviceId;
    }

    /**
     * 收到设备结果：更新最近在线时间与状态；若此前为离线，则补写上/下线事件、推送上线事件并恢复离线告警。
     */
    public synchronized void markOnline(String deviceId, String siteId, String haGroupId, String previousStatus, long now) {
        jdbc.update("UPDATE device SET last_seen_at = ?, last_status = 'online' WHERE id = ?", now, deviceId);
        if ("offline".equals(previousStatus)) {
            Long downAt = lastDownAt(deviceId);
            jdbc.update("INSERT INTO offline_event (site_id, device_id, status, at, duration_ms) VALUES (?, ?, 'up', ?, ?)",
                    siteId, deviceId, now, downAt == null ? null : Math.max(0, now - downAt));
            events.publish(Event.of(Topics.DEVICE_STATUS, siteId, now, statusPayload(deviceId, "online", now)));
            alarms.recover(offlineDedupKey(deviceId, haGroupId), now);
        }
    }

    /**
     * 扫描设备离线：最近一次成功采集时间早于 now - 离线阈值，且尚未被标记离线。
     *
     * @return 本次新判定为离线的设备数
     */
    public synchronized int detectOffline(long now) {
        List<OfflineCandidate> candidates = jdbc.query(
                "SELECT d.id, d.site_id, d.name, d.ha_group_id, d.ha_role, d.last_seen_at "
                        + "FROM device d JOIN site s ON s.id = d.site_id "
                        + "WHERE d.deleted_at IS NULL AND d.enabled = 1 AND s.deleted_at IS NULL "
                        + "AND d.last_seen_at IS NOT NULL AND (d.last_status IS NULL OR d.last_status <> 'offline')",
                (rs, i) -> new OfflineCandidate(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getLong(6)));
        int offlineCount = 0;
        for (OfflineCandidate d : candidates) {
            if (now - d.lastSeenAt() <= offlineThresholdMs) {
                continue;
            }
            if ("secondary".equalsIgnoreCase(d.haRole())) {
                continue; // 备机不直采，不报离线
            }
            jdbc.update("UPDATE device SET last_status = 'offline' WHERE id = ?", d.id());
            jdbc.update("INSERT INTO offline_event (site_id, device_id, status, at) VALUES (?, ?, 'down', ?)",
                    d.siteId(), d.id(), now);
            events.publish(Event.of(Topics.DEVICE_STATUS, d.siteId(), now, statusPayload(d.id(), "offline", d.lastSeenAt())));
            boolean inHaGroup = d.haGroupId() != null && !d.haGroupId().isBlank();
            alarms.raise(d.siteId(), d.id(), d.haGroupId(), TYPE_DEVICE_OFFLINE, inHaGroup ? "P1" : "P2",
                    "设备离线：" + d.name(), offlineDedupKey(d.id(), d.haGroupId()), 1, now);
            offlineCount++;
        }
        return offlineCount;
    }

    /**
     * 检查各启用站点的档位变化；首次观察只记录不推送，之后仅在变化时推送 {@code site.slot}。
     */
    public synchronized List<SlotChange> detectSlotChanges(long now) {
        List<SiteSlotRow> sites = jdbc.query(
                "SELECT id, code, timezone, calendar_code, policy_id FROM site WHERE deleted_at IS NULL AND status = 'enabled'",
                (rs, i) -> new SiteSlotRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)));
        List<SlotChange> changes = new ArrayList<>();
        Instant instant = Instant.ofEpochMilli(now);
        for (SiteSlotRow s : sites) {
            TradePolicy policy = policies.load(s.policyId());
            SlotDecision decision = slotPolicy.decide(instant, zoneOf(s.timezone()), policy, calendar, s.calendarCode());
            String previous = lastSlots.put(s.id(), decision.slot().name());
            if (previous != null && !previous.equals(decision.slot().name())) {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("siteId", s.id());
                payload.put("siteCode", s.code());
                payload.put("slot", decision.slot().name());
                payload.put("previousSlot", previous);
                payload.put("nextSwitchAt", decision.nextSwitchAt().toEpochMilli());
                events.publish(Event.of(Topics.SITE_SLOT, s.id(), now, payload));
                changes.add(new SlotChange(s.id(), previous, decision.slot().name(), decision.nextSwitchAt().toEpochMilli()));
            }
        }
        return changes;
    }

    /** 当前各启用站点的档位（站点编码 → 档位），供健康检查展示。 */
    public Map<String, String> activeSlots(long now) {
        List<SiteSlotRow> sites = jdbc.query(
                "SELECT id, code, timezone, calendar_code, policy_id FROM site WHERE deleted_at IS NULL AND status = 'enabled' ORDER BY code",
                (rs, i) -> new SiteSlotRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)));
        Map<String, String> result = new LinkedHashMap<>();
        Instant instant = Instant.ofEpochMilli(now);
        for (SiteSlotRow s : sites) {
            TradePolicy policy = policies.load(s.policyId());
            SlotDecision decision = slotPolicy.decide(instant, zoneOf(s.timezone()), policy, calendar, s.calendarCode());
            result.put(s.code(), decision.slot().name());
        }
        return result;
    }

    /** 归档超过保留期的已恢复告警。 */
    public int archiveRecoveredAlarms(long now) {
        return alarms.autoArchive(now, recoveredRetainMs);
    }

    private Long lastDownAt(String deviceId) {
        List<Long> rows = jdbc.query("SELECT at FROM offline_event WHERE device_id = ? AND status = 'down' ORDER BY at DESC LIMIT 1",
                (rs, i) -> rs.getLong(1), deviceId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static Map<String, Object> statusPayload(String deviceId, String status, long since) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("deviceId", deviceId);
        payload.put("status", status);
        payload.put("since", since);
        return payload;
    }

    private static ZoneId zoneOf(String timezone) {
        try {
            return timezone == null || timezone.isBlank() ? ZoneId.of("Asia/Shanghai") : ZoneId.of(timezone.trim());
        } catch (RuntimeException e) {
            log.warn("站点时区无效，按 Asia/Shanghai 处理：timezone={}", timezone);
            return ZoneId.of("Asia/Shanghai");
        }
    }

    private record OfflineCandidate(String id, String siteId, String name, String haGroupId, String haRole, long lastSeenAt) {
    }

    private record SiteSlotRow(String id, String code, String timezone, String calendarCode, String policyId) {
    }

    /** 站点档位切换记录。 */
    public record SlotChange(String siteId, String fromSlot, String toSlot, long nextSwitchAt) {
    }
}
