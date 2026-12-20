package com.netops.platform.core.monitor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.netops.platform.core.alarm.AlarmEvent;
import com.netops.platform.core.alarm.AlarmService;
import com.netops.platform.core.alarm.AlarmState;
import com.netops.platform.core.event.Event;
import com.netops.platform.core.event.EventBus;
import com.netops.platform.core.event.Topics;
import com.netops.platform.core.schedule.PolicyRepository;
import com.netops.platform.core.schedule.SlotPolicyService;
import com.netops.platform.core.support.TestDatabase;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

class MonitorServiceTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final long NOW = 1_800_000_000_000L;

    @TempDir
    Path dir;
    private JdbcTemplate jdbc;
    private List<Event> events;
    private AlarmService alarms;
    private MonitorService monitor;

    @BeforeEach
    void setUp() {
        jdbc = TestDatabase.open(dir, "monitor.db");
        TestDatabase.insertSite(jdbc, "s-01", "SH-IDC-01", "direct");
        jdbc.update("INSERT INTO ha_group (id, site_id, name, vendor, member_count) VALUES ('h-1', 's-01', '防火墙 HA', 'fortinet', 2)");
        TestDatabase.insertDevice(jdbc, "d-1", "s-01", "交换机-1", "10.0.0.1", "S5735", null);
        TestDatabase.insertDevice(jdbc, "d-2", "s-01", "防火墙-备", "10.0.0.2", "FortiGate-110F", "fortigate-110f");
        TestDatabase.insertDevice(jdbc, "d-3", "s-01", "防火墙-主", "10.0.0.3", "FortiGate-110F", "fortigate-110f");
        jdbc.update("UPDATE device SET ha_group_id = 'h-1', ha_role = 'secondary' WHERE id = 'd-2'");
        jdbc.update("UPDATE device SET ha_group_id = 'h-1', ha_role = 'primary' WHERE id = 'd-3'");

        EventBus bus = new EventBus();
        events = new ArrayList<>();
        bus.subscribe(Topics.ALL, events::add);
        alarms = new AlarmService(jdbc, bus);
        monitor = new MonitorService(jdbc, bus, alarms, new SlotPolicyService(), (code, date) -> Optional.empty(),
                new PolicyRepository(jdbc), 90_000L, 86_400_000L);
    }

    private static long shanghai(int year, int month, int day, int hour, int minute) {
        return LocalDateTime.of(year, month, day, hour, minute).atZone(SHANGHAI).toInstant().toEpochMilli();
    }

    @Test
    void detectOfflineRaisesAlarmsAndPublishesStatusEvents() {
        jdbc.update("UPDATE device SET last_seen_at = ? WHERE id = 'd-1'", NOW - 91_000L);
        jdbc.update("UPDATE device SET last_seen_at = ? WHERE id = 'd-3'", NOW - 91_000L);
        // 备机很久没上报：不做直采，既不标记离线也不告警
        jdbc.update("UPDATE device SET last_seen_at = ? WHERE id = 'd-2'", NOW - 500_000L);

        int count = monitor.detectOffline(NOW);
        assertEquals(2, count);

        assertEquals("offline", jdbc.queryForObject("SELECT last_status FROM device WHERE id = 'd-1'", String.class));
        assertEquals("offline", jdbc.queryForObject("SELECT last_status FROM device WHERE id = 'd-3'", String.class));
        assertEquals(null, jdbc.queryForObject("SELECT last_status FROM device WHERE id = 'd-2'", String.class));

        AlarmEvent single = alarms.findOpen(MonitorService.offlineDedupKey("d-1", null)).orElseThrow();
        assertEquals(AlarmState.ACTIVE.code(), single.state());
        assertEquals("P2", single.level());
        assertEquals("device_offline", single.type());
        assertEquals("设备离线：交换机-1", single.title());

        // HA 组主设备：P1，告警记录 ha_group_id，去重键按 HA 组
        AlarmEvent ha = alarms.findOpen(MonitorService.offlineDedupKey("d-3", "h-1")).orElseThrow();
        assertEquals("P1", ha.level());
        assertEquals("h-1", ha.haGroupId());
        assertEquals("device_offline:hg:h-1", ha.dedupKey());

        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM offline_event WHERE status = 'down'", Integer.class));
        long offlineEvents = events.stream().filter(e -> Topics.DEVICE_STATUS.equals(e.topic())
                && "offline".equals(e.payload().get("status"))).count();
        assertEquals(2, offlineEvents);
        assertEquals(2, events.stream().filter(e -> Topics.ALARM_RAISED.equals(e.topic())).count());

        // 再次扫描不重复告警、不重复发事件
        events.clear();
        assertEquals(0, monitor.detectOffline(NOW + 5_000L));
        assertTrue(events.isEmpty());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM offline_event WHERE status = 'down'", Integer.class));
    }

    @Test
    void deviceWithinThresholdStaysOnline() {
        jdbc.update("UPDATE device SET last_seen_at = ? WHERE id = 'd-1'", NOW - 50_000L);
        assertEquals(0, monitor.detectOffline(NOW));
        assertEquals(null, jdbc.queryForObject("SELECT last_status FROM device WHERE id = 'd-1'", String.class));
        // 恰好等于阈值不判定离线（超过阈值才离线）
        jdbc.update("UPDATE device SET last_seen_at = ? WHERE id = 'd-1'", NOW - 90_000L);
        assertEquals(0, monitor.detectOffline(NOW));
        assertEquals(1, monitor.detectOffline(NOW + 1L));
    }

    @Test
    void markOnlineAfterOfflineEmitsEventsAndRecoversAlarm() {
        jdbc.update("UPDATE device SET last_seen_at = ? WHERE id = 'd-1'", NOW - 91_000L);
        assertEquals(1, monitor.detectOffline(NOW));
        events.clear();

        monitor.markOnline("d-1", "s-01", null, "offline", NOW + 5_000L);

        Map<String, Object> device = jdbc.queryForMap("SELECT last_status, last_seen_at FROM device WHERE id = 'd-1'");
        assertEquals("online", device.get("last_status"));
        assertEquals(NOW + 5_000L, ((Number) device.get("last_seen_at")).longValue());

        Map<String, Object> up = jdbc.queryForMap(
                "SELECT status, at, duration_ms FROM offline_event WHERE device_id = 'd-1' AND status = 'up'");
        assertEquals(NOW + 5_000L, ((Number) up.get("at")).longValue());
        assertEquals(5_000L, ((Number) up.get("duration_ms")).longValue());

        assertEquals("recovered", jdbc.queryForObject(
                "SELECT state FROM alarm_event WHERE dedup_key = ?", String.class, MonitorService.offlineDedupKey("d-1", null)));

        Event statusEvent = events.stream().filter(e -> Topics.DEVICE_STATUS.equals(e.topic())).findFirst().orElse(null);
        assertNotNull(statusEvent);
        assertEquals("online", statusEvent.payload().get("status"));
        assertTrue(events.stream().anyMatch(e -> Topics.ALARM_RECOVERED.equals(e.topic())));

        // 之前为 null（首次上线）时不发上线事件
        events.clear();
        monitor.markOnline("d-2", "s-01", "h-1", null, NOW + 6_000L);
        assertTrue(events.isEmpty());
    }

    @Test
    void detectSlotChangesPublishesOnlyOnTransition() {
        long tradingTime = shanghai(2025, 3, 3, 10, 0);   // 周一 10:00
        long postCloseTime = shanghai(2025, 3, 3, 15, 5); // 周一 15:05

        // 首次观察只记录，不推送
        assertTrue(monitor.detectSlotChanges(tradingTime).isEmpty());
        assertTrue(events.isEmpty());

        // 同一档位不变
        assertTrue(monitor.detectSlotChanges(tradingTime + 60_000L).isEmpty());

        // 10:00 → 15:05：TRADING → POST_CLOSE
        List<MonitorService.SlotChange> changes = monitor.detectSlotChanges(postCloseTime);
        assertEquals(1, changes.size());
        MonitorService.SlotChange change = changes.get(0);
        assertEquals("s-01", change.siteId());
        assertEquals("TRADING", change.fromSlot());
        assertEquals("POST_CLOSE", change.toSlot());
        assertEquals(shanghai(2025, 3, 3, 15, 30), change.nextSwitchAt());

        Event slotEvent = events.stream().filter(e -> Topics.SITE_SLOT.equals(e.topic())).findFirst().orElseThrow();
        assertEquals("s-01", slotEvent.siteId());
        assertEquals("POST_CLOSE", slotEvent.payload().get("slot"));
        assertEquals("TRADING", slotEvent.payload().get("previousSlot"));
        assertEquals("SH-IDC-01", slotEvent.payload().get("siteCode"));
        assertEquals(shanghai(2025, 3, 3, 15, 30), slotEvent.payload().get("nextSwitchAt"));

        events.clear();
        assertTrue(monitor.detectSlotChanges(postCloseTime + 60_000L).isEmpty());
        assertTrue(events.isEmpty());
    }

    @Test
    void activeSlotsAndArchiveRecovered() {
        assertEquals(Map.of("SH-IDC-01", "TRADING"), monitor.activeSlots(shanghai(2025, 3, 3, 10, 0)));
        assertEquals(Map.of("SH-IDC-01", "STANDARD"), monitor.activeSlots(shanghai(2025, 3, 8, 10, 0))); // 周六
        assertEquals(Map.of("SH-IDC-01", "NIGHT"), monitor.activeSlots(shanghai(2025, 3, 3, 23, 0)));

        AlarmEvent a = alarms.raise("s-01", "d-1", null, "x", "P3", "t", "k", 1, 1000L);
        alarms.recover("k", 2000L);
        assertEquals(0, monitor.archiveRecoveredAlarms(2000L + 86_400_000L - 1));
        assertEquals(1, monitor.archiveRecoveredAlarms(2000L + 86_400_000L + 1));
        assertEquals("cleared", alarms.findById(a.id()).orElseThrow().state());
        assertFalse(alarms.findOpen("k").isPresent());
    }
}
