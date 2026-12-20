package com.netops.platform.core.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class AuditServiceTest {

    private static final long FIXED_AT = Instant.parse("2025-03-03T02:00:00Z").toEpochMilli();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path dir;
    private JdbcTemplate jdbc;
    private AuditService service;

    @BeforeEach
    void setUp() {
        String url = "jdbc:sqlite:" + dir.resolve("audit-test.db").toAbsolutePath();
        Flyway.configure().dataSource(url, null, null).locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(new DriverManagerDataSource(url));
        Clock fixed = Clock.fixed(Instant.ofEpochMilli(FIXED_AT), ZoneOffset.UTC);
        service = new AuditService(jdbc, MAPPER, fixed);
    }

    @Test
    void appendsRecordWithSnapshotsAndFixedTimestamp() throws Exception {
        long id = service.record("s-01", "u-1", "device.update", "device", "d-1001",
                Map.of("name", "旧名称"), Map.of("name", "新名称"), "10.0.0.8", "trace-abc");

        assertTrue(id > 0);
        List<AuditEntry> rows = service.search(new AuditFilter("s-01", null, "device.update", null, null, null, null, null, null));
        assertEquals(1, rows.size());
        AuditEntry e = rows.get(0);
        assertEquals(id, e.id());
        assertEquals("s-01", e.siteId());
        assertEquals("u-1", e.userId());
        assertEquals("device.update", e.action());
        assertEquals("device", e.objectType());
        assertEquals("d-1001", e.objectId());
        assertEquals("10.0.0.8", e.ip());
        assertEquals("trace-abc", e.traceId());
        assertEquals(FIXED_AT, e.at());
        JsonNode before = MAPPER.readTree(e.before());
        JsonNode after = MAPPER.readTree(e.after());
        assertEquals("旧名称", before.get("name").asText());
        assertEquals("新名称", after.get("name").asText());
    }

    @Test
    void recordWithoutSnapshotsStoresNulls() {
        long id = service.record("s-01", "u-1", "alarm.ack", "alarm", "a-1", "10.0.0.8", "trace-1");
        assertTrue(id > 0);
        AuditEntry e = service.search(new AuditFilter(null, null, "alarm.ack", null, null, null, null, null, null)).get(0);
        assertNull(e.before());
        assertNull(e.after());
        assertNull(e.siteId() == null ? null : e.siteId().isEmpty() ? null : null);
        assertEquals("s-01", e.siteId());
    }

    @Test
    void searchFiltersAndOrdersByTimeDesc() {
        service.record("s-01", "u-1", "device.create", "device", "d-1", "1.1.1.1", "t1");
        service.record("s-02", "u-2", "device.create", "device", "d-2", "1.1.1.2", "t2");
        service.record("s-01", "u-1", "site.update", "site", "s-01", "1.1.1.3", "t3");
        service.record("s-01", "u-3", "alarm.ack", "alarm", "a-9", "1.1.1.4", "t4");

        // 按站点
        assertEquals(3, service.search(AuditFilter.bySite("s-01")).size());
        // 按对象类型 + 对象 ID
        assertEquals(1, service.search(new AuditFilter(null, null, null, "device", "d-2", null, null, null, null)).size());
        // 按用户
        assertEquals(2, service.search(new AuditFilter(null, "u-1", null, null, null, null, null, null, null)).size());
        // 按时间范围（固定时钟下全部同刻，范围包含边界）
        assertEquals(4, service.search(new AuditFilter(null, null, null, null, null, FIXED_AT, FIXED_AT, null, null)).size());
        assertEquals(0, service.search(new AuditFilter(null, null, null, null, null, FIXED_AT + 1, null, null, null)).size());
        // 分页：同刻按 id 倒序
        List<AuditEntry> page = service.search(new AuditFilter("s-01", null, null, null, null, null, null, 2, 1));
        assertEquals(2, page.size());
        List<AuditEntry> all = service.search(AuditFilter.bySite("s-01"));
        assertEquals(all.get(1).id(), page.get(0).id());
        assertEquals(all.get(2).id(), page.get(1).id());
    }

    @Test
    void validatesActionAndFilter() {
        assertThrows(IllegalArgumentException.class, () -> service.record(null, null, " ", "device", "d", null, null));
        assertThrows(IllegalArgumentException.class, () -> new AuditFilter(null, null, null, null, null, 10L, 5L, null, null));
        AuditFilter clamped = new AuditFilter(null, null, null, null, null, null, null, 99999, -3);
        assertEquals(AuditFilter.MAX_LIMIT, clamped.limit());
        assertEquals(0, clamped.offset());
        assertEquals(AuditFilter.DEFAULT_LIMIT, new AuditFilter(null, null, null, null, null, null, null, null, null).limit());
    }

    @Test
    void unserializableSnapshotFailsLoudly() {
        assertThrows(IllegalStateException.class, () ->
                service.record("s-01", "u-1", "device.update", "device", "d-1", new Object(), null, "1.1.1.1", "t"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Integer.class));
    }

    @Test
    void serviceExposesNoUpdateOrDeleteOperations() {
        boolean hasMutatingMethod = Arrays.stream(AuditService.class.getDeclaredMethods())
                .filter(m -> java.lang.reflect.Modifier.isPublic(m.getModifiers()))
                .anyMatch(m -> {
                    String n = m.getName().toLowerCase();
                    return n.contains("delete") || n.contains("update") || n.contains("remove");
                });
        assertTrue(!hasMutatingMethod, "审计服务不应提供更新或删除方法");
    }
}
