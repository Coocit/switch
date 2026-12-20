package com.netops.platform.core.collector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.netops.platform.core.alarm.AlarmEvent;
import com.netops.platform.core.alarm.AlarmService;
import com.netops.platform.core.alarm.AlarmState;
import com.netops.platform.core.event.Event;
import com.netops.platform.core.event.EventBus;
import com.netops.platform.core.event.Topics;
import com.netops.platform.core.monitor.MonitorService;
import com.netops.platform.core.profile.ProfileService;
import com.netops.platform.core.schedule.PolicyRepository;
import com.netops.platform.core.schedule.SlotPolicyService;
import com.netops.platform.core.support.TestDatabase;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

class ResultIngestorTest {

    private static final long T0 = 1_800_000_000_000L;

    @TempDir
    Path dir;
    private JdbcTemplate jdbc;
    private List<Event> events;
    private AlarmService alarms;
    private MonitorService monitor;
    private ResultIngestor ingestor;

    @BeforeEach
    void setUp() {
        jdbc = TestDatabase.open(dir, "ingest.db");
        TestDatabase.insertSite(jdbc, "s-01", "SH-IDC-01", "direct");
        TestDatabase.insertSite(jdbc, "s-02", "SZ-IDC-02", "direct");
        TestDatabase.insertDevice(jdbc, "d-101", "s-01", "核心交换机", "10.10.0.1", "S5735", null);
        TestDatabase.insertDevice(jdbc, "d-102", "s-01", "防火墙-110F", "10.10.0.2", "FortiGate-110F", "fortigate-110f");
        TestDatabase.insertDevice(jdbc, "d-103", "s-01", "华为CE", "10.10.0.3", "CE6865", "huawei-vrp");
        TestDatabase.insertDevice(jdbc, "d-104", "s-01", "思科C2960", "10.10.0.4", "WS-C2960X", "cisco-ios");

        EventBus bus = new EventBus();
        events = new ArrayList<>();
        bus.subscribe(Topics.ALL, events::add);
        alarms = new AlarmService(jdbc, bus);
        monitor = new MonitorService(jdbc, bus, alarms, new SlotPolicyService(), (code, date) -> Optional.empty(),
                new PolicyRepository(jdbc), 90_000L, 86_400_000L);
        ingestor = new ResultIngestor(jdbc, new DeviceProfileResolver(new ProfileService()), monitor);
    }

    private static ResultPayload.ResultValue val(String oid, String index, String type, Object value) {
        return new ResultPayload.ResultValue(oid, index, type, value);
    }

    private static ResultPayload ok(String deviceId, long collectedAt, ResultPayload.ResultValue... values) {
        return new ResultPayload("result/v0", "j-" + deviceId, "s-01", deviceId, collectedAt, List.of(values), false, null);
    }

    private Double metric(String deviceId, String metric, long portId) {
        List<Double> rows = jdbc.query("SELECT value FROM metric_point WHERE device_id = ? AND metric = ? AND port_id = ? ORDER BY at DESC LIMIT 1",
                (rs, i) -> rs.getDouble(1), deviceId, metric, portId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private int metricCount(String deviceId, String metric) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM metric_point WHERE device_id = ? AND metric = ?", Integer.class, deviceId, metric);
        return n == null ? 0 : n;
    }

    @Test
    void genericResultStoresScalarAndPortsAndMarksOnline() {
        IngestOutcome outcome = ingestor.ingest("s-01", ok("d-101", T0,
                val("1.3.6.1.2.1.1.3.0", null, "timeticks", 123456),
                val("1.3.6.1.2.1.2.2.1.1.1", "1", "integer", 1),
                val("1.3.6.1.2.1.2.2.1.2.1", "1", "string", "GigabitEthernet0/0/1"),
                val("1.3.6.1.2.1.2.2.1.7.1", "1", "integer", 1),
                val("1.3.6.1.2.1.2.2.1.8.1", "1", "integer", 1),
                val("1.3.6.1.2.1.31.1.1.1.15.1", "1", "gauge", 1000),
                val("1.3.6.1.2.1.2.2.1.1.2", "2", "integer", 2),
                val("1.3.6.1.2.1.2.2.1.2.2", "2", "string", "GigabitEthernet0/0/2"),
                val("1.3.6.1.2.1.2.2.1.8.2", "2", "integer", 2)), T0);

        assertEquals(IngestOutcome.ACCEPTED, outcome.status());
        assertNull(outcome.message());
        assertEquals(123456.0, metric("d-101", "sys_uptime", 0L));
        assertEquals(1, metricCount("d-101", "sys_uptime"));

        Map<String, Object> device = jdbc.queryForMap("SELECT last_status, last_seen_at FROM device WHERE id = 'd-101'");
        assertEquals("online", device.get("last_status"));
        assertEquals(T0, ((Number) device.get("last_seen_at")).longValue());

        List<Map<String, Object>> ports = jdbc.queryForList(
                "SELECT if_index, if_name, if_descr, admin_status, oper_status, speed_mbps FROM device_port WHERE device_id = 'd-101' ORDER BY if_index");
        assertEquals(2, ports.size());
        assertEquals("GigabitEthernet0/0/1", ports.get(0).get("if_name"));
        assertEquals("up", ports.get(0).get("admin_status"));
        assertEquals("up", ports.get(0).get("oper_status"));
        assertEquals(1000, ((Number) ports.get(0).get("speed_mbps")).intValue());
        assertEquals("GigabitEthernet0/0/2", ports.get(1).get("if_name"));
        assertNull(ports.get(1).get("admin_status"));
        assertEquals("down", ports.get(1).get("oper_status"));
        assertNull(ports.get(1).get("speed_mbps"));
    }

    @Test
    void duplicateResultIsIdempotent() {
        ResultPayload payload = ok("d-101", T0, val("1.3.6.1.2.1.1.3.0", null, "timeticks", 100));
        assertEquals(IngestOutcome.ACCEPTED, ingestor.ingest("s-01", payload, T0).status());
        IngestOutcome again = ingestor.ingest("s-01", payload, T0 + 5000L);
        assertEquals(IngestOutcome.DUPLICATE, again.status());
        assertEquals(1, metricCount("d-101", "sys_uptime"));
        // 新采集时刻的数据正常入库
        assertEquals(IngestOutcome.ACCEPTED, ingestor.ingest("s-01",
                ok("d-101", T0 + 60_000L, val("1.3.6.1.2.1.1.3.0", null, "timeticks", 160)), T0 + 60_000L).status());
        assertEquals(2, metricCount("d-101", "sys_uptime"));
    }

    @Test
    void fortigateScalarMetricsAreStored() {
        IngestOutcome outcome = ingestor.ingest("s-01", ok("d-102", T0,
                val("1.3.6.1.4.1.12356.101.4.1.3.0", null, "integer", 37),
                val("1.3.6.1.4.1.12356.101.4.1.4.0", null, "integer", 45),
                val("1.3.6.1.4.1.12356.101.4.1.8.0", null, "integer", 1500),
                val("1.3.6.1.4.1.12356.101.4.1.9.0", null, "integer", 25)), T0);
        assertEquals(IngestOutcome.ACCEPTED, outcome.status());
        assertEquals(37.0, metric("d-102", "cpu_usage", 0L));
        assertEquals(45.0, metric("d-102", "mem_usage", 0L));
        assertEquals(1500.0, metric("d-102", "sessions", 0L));
        assertEquals(25.0, metric("d-102", "session_rate_1", 0L));
        assertEquals("online", jdbc.queryForObject("SELECT last_status FROM device WHERE id = 'd-102'", String.class));
    }

    @Test
    void huaweiWalkValuesAreAggregatedByMax() {
        String base = "1.3.6.1.4.1.2011.5.25.31.1.1.1.1";
        IngestOutcome outcome = ingestor.ingest("s-01", ok("d-103", T0,
                // 显式 index 字段
                val(base + ".5.1", "1", "integer", 20),
                val(base + ".5.2", "2", "integer", 55),
                // 仅靠 OID 后缀识别索引
                val(base + ".5.3", null, "integer", 30),
                val(base + ".7.1", "1", "integer", 40),
                val(base + ".7.2", "2", "integer", 60),
                val(base + ".11.1", "1", "integer", 45)), T0);
        assertEquals(IngestOutcome.ACCEPTED, outcome.status());
        assertEquals(55.0, metric("d-103", "cpu_usage", 0L));
        assertEquals(60.0, metric("d-103", "mem_usage", 0L));
        assertEquals(45.0, metric("d-103", "temperature", 0L));
        assertEquals(0, metricCount("d-103", "sys_uptime"));
    }

    @Test
    void ciscoDerivedMemoryUsageIsComputedFromSums() {
        String cpu = "1.3.6.1.4.1.9.2.1.56.1.8";
        String used = "1.3.6.1.4.1.9.2.1.8.1.5";
        String free = "1.3.6.1.4.1.9.2.1.8.1.6";
        IngestOutcome outcome = ingestor.ingest("s-01", ok("d-104", T0,
                val(cpu + ".1", "1", "integer", 12),
                val(cpu + ".2", "2", "integer", 18),
                val(used + ".1", "1", "gauge", 100),
                val(used + ".2", "2", "gauge", 200),
                val(free + ".1", "1", "gauge", 300),
                val(free + ".2", "2", "gauge", 400)), T0);
        assertEquals(IngestOutcome.ACCEPTED, outcome.status());
        assertEquals(18.0, metric("d-104", "cpu_usage", 0L));
        assertEquals(300.0, metric("d-104", "mem_used", 0L));
        assertEquals(700.0, metric("d-104", "mem_free", 0L));
        assertEquals(30.0, metric("d-104", "mem_usage", 0L), 1e-9);
    }

    @Test
    void errorResultIsAcceptedButDoesNotMarkOnline() {
        ResultPayload failed = new ResultPayload("result/v0", "j-d-101", "s-01", "d-101", T0, List.of(), false,
                new ResultPayload.ResultError("TIMEOUT", "请求超时"));
        IngestOutcome outcome = ingestor.ingest("s-01", failed, T0);
        assertEquals(IngestOutcome.ACCEPTED, outcome.status());
        assertEquals("采集失败：TIMEOUT", outcome.message());
        assertNull(jdbc.queryForObject("SELECT last_status FROM device WHERE id = 'd-101'", String.class));
        assertNull(jdbc.queryForObject("SELECT last_seen_at FROM device WHERE id = 'd-101'", Long.class));
        assertEquals(0, metricCount("d-101", "sys_uptime"));
    }

    @Test
    void rejectsInvalidResults() {
        ResultPayload.ResultValue uptime = val("1.3.6.1.2.1.1.3.0", null, "timeticks", 100);
        // 设备不属于采集器站点
        assertEquals(IngestOutcome.REJECTED, ingestor.ingest("s-02", ok("d-101", T0, uptime), T0).status());
        // 设备不存在
        assertEquals(IngestOutcome.REJECTED, ingestor.ingest("s-01", ok("d-999", T0, uptime), T0).status());
        // 协议不支持
        ResultPayload badProtocol = new ResultPayload("result/v9", "j-d-101", "s-01", "d-101", T0, List.of(uptime), false, null);
        assertEquals(IngestOutcome.REJECTED, ingestor.ingest("s-01", badProtocol, T0).status());
        // collectedAt 无效
        assertEquals(IngestOutcome.REJECTED, ingestor.ingest("s-01", ok("d-101", 0L, uptime), T0).status());
        // 空结果
        assertEquals(IngestOutcome.REJECTED, ingestor.ingest("s-01", null, T0).status());
        // 已删除设备
        jdbc.update("UPDATE device SET deleted_at = 1 WHERE id = 'd-102'");
        assertEquals(IngestOutcome.REJECTED, ingestor.ingest("s-01", ok("d-102", T0, uptime), T0).status());
        // 被拒绝的结果不会把设备标记为在线
        assertNull(jdbc.queryForObject("SELECT last_status FROM device WHERE id = 'd-101'", String.class));
        assertEquals(0, metricCount("d-101", "sys_uptime"));
    }

    @Test
    void ingestAfterOfflineRecoversDeviceAndAlarm() {
        // 先制造离线现场：告警 active、设备状态 offline、一条 down 事件
        AlarmEvent alarm = alarms.raise("s-01", "d-101", null, "device_offline", "P2", "设备离线：核心交换机",
                MonitorService.offlineDedupKey("d-101", null), 1, T0 - 1000L);
        assertEquals(AlarmState.ACTIVE.code(), alarm.state());
        jdbc.update("UPDATE device SET last_status = 'offline', last_seen_at = ? WHERE id = 'd-101'", T0 - 100_000L);
        jdbc.update("INSERT INTO offline_event (site_id, device_id, status, at) VALUES ('s-01', 'd-101', 'down', ?)", T0 - 100_000L);
        events.clear();

        IngestOutcome outcome = ingestor.ingest("s-01", ok("d-101", T0, val("1.3.6.1.2.1.1.3.0", null, "timeticks", 999)), T0);
        assertEquals(IngestOutcome.ACCEPTED, outcome.status());

        Map<String, Object> device = jdbc.queryForMap("SELECT last_status, last_seen_at FROM device WHERE id = 'd-101'");
        assertEquals("online", device.get("last_status"));
        assertEquals(T0, ((Number) device.get("last_seen_at")).longValue());

        Map<String, Object> upEvent = jdbc.queryForMap(
                "SELECT status, at, duration_ms FROM offline_event WHERE device_id = 'd-101' AND status = 'up'");
        assertEquals(T0, ((Number) upEvent.get("at")).longValue());
        assertEquals(100_000L, ((Number) upEvent.get("duration_ms")).longValue());

        assertEquals("recovered", jdbc.queryForObject("SELECT state FROM alarm_event WHERE id = ?", String.class, alarm.id()));
        assertEquals(T0, ((Number) jdbc.queryForObject("SELECT recovered_at FROM alarm_event WHERE id = ?", Long.class, alarm.id())).longValue());

        Event statusEvent = events.stream().filter(e -> Topics.DEVICE_STATUS.equals(e.topic())).findFirst().orElse(null);
        assertNotNull(statusEvent);
        assertEquals("online", statusEvent.payload().get("status"));
        assertEquals("d-101", statusEvent.payload().get("deviceId"));
        Event recoveredEvent = events.stream().filter(e -> Topics.ALARM_RECOVERED.equals(e.topic())).findFirst().orElse(null);
        assertNotNull(recoveredEvent);
        assertEquals(alarm.id(), recoveredEvent.payload().get("alarmId"));
        assertFalse(events.stream().anyMatch(e -> Topics.ALARM_RAISED.equals(e.topic())));
    }
}
