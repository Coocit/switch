package com.netops.platform.core.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.netops.platform.core.schedule.SlotParams;
import com.netops.platform.core.schedule.TradePolicy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalTime;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MigrationTest {

    private static final List<String> EXPECTED_TABLES = List.of(
            "sys_role", "sys_user", "sys_user_site", "sys_login_ip_rule", "api_token", "sys_setting",
            "secret_ref", "audit_log", "site", "site_tunnel", "collector", "collector_token", "ha_group",
            "area", "device_group", "device", "device_port", "topology_node", "topology_link",
            "topology_checkpoint", "collect_job", "metric_point", "host_metric", "syslog_record",
            "trap_record", "alarm_rule", "alarm_event", "alarm_notify_log", "offline_event",
            "ha_role_event", "task", "report", "trade_calendar", "trade_policy", "schema_version_note");

    @TempDir
    Path dir;

    private String url() {
        return "jdbc:sqlite:" + dir.resolve("netops-test.db").toAbsolutePath();
    }

    private static Flyway flyway(String url) {
        return Flyway.configure().dataSource(url, null, null).locations("classpath:db/migration").load();
    }

    @Test
    void migratesEmptyDatabaseAndIsIdempotent() throws Exception {
        String url = url();
        MigrateResult first = flyway(url).migrate();
        assertTrue(first.success);
        assertEquals(3, first.migrationsExecuted);

        try (Connection c = DriverManager.getConnection(url); Statement st = c.createStatement()) {
            Set<String> tables = new TreeSet<>();
            try (ResultSet rs = st.executeQuery(
                    "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'")) {
                while (rs.next()) {
                    tables.add(rs.getString(1));
                }
            }
            for (String expected : EXPECTED_TABLES) {
                assertTrue(tables.contains(expected), "缺少表：" + expected);
            }
            assertTrue(tables.contains("flyway_schema_history"));

            // V2 增量：采集器长期令牌摘要列与唯一索引
            Set<String> collectorColumns = new TreeSet<>();
            try (ResultSet rs = st.executeQuery("PRAGMA table_info(collector)")) {
                while (rs.next()) {
                    collectorColumns.add(rs.getString("name"));
                }
            }
            assertTrue(collectorColumns.contains("token_hash"), "collector 缺少 token_hash 列");
            assertTrue(collectorColumns.contains("last_ip"), "collector 缺少 last_ip 列");
            try (ResultSet rs = st.executeQuery(
                    "SELECT COUNT(*) FROM sqlite_master WHERE type = 'index' AND name = 'uk_collector_token_hash'")) {
                rs.next();
                assertEquals(1, rs.getInt(1));
            }

            // V3 增量：隧道站点令牌引用列（只存 secret:// 引用）
            Set<String> tunnelColumns = new TreeSet<>();
            try (ResultSet rs = st.executeQuery("PRAGMA table_info(site_tunnel)")) {
                while (rs.next()) {
                    tunnelColumns.add(rs.getString("name"));
                }
            }
            assertTrue(tunnelColumns.contains("site_token_ref"), "site_tunnel 缺少 site_token_ref 列");
        }

        // 再次迁移不重复执行，校验通过
        MigrateResult second = flyway(url).migrate();
        assertEquals(0, second.migrationsExecuted);
        assertTrue(flyway(url).validateWithResult().validationSuccessful);
    }

    @Test
    void seedsRolesPolicyAndSettings() throws Exception {
        String url = url();
        flyway(url).migrate();
        try (Connection c = DriverManager.getConnection(url); Statement st = c.createStatement()) {
            assertEquals(4, intQuery(st, "SELECT COUNT(*) FROM sys_role"));
            String perms = stringQuery(st, "SELECT permissions FROM sys_role WHERE code = 'admin'");
            assertTrue(perms.contains("setting:manage") && perms.contains("audit:read") && perms.contains("user:manage"), perms);
            assertTrue(stringQuery(st, "SELECT permissions FROM sys_role WHERE code = 'viewer'").equals(
                    "[\"device:read\",\"topology:read\",\"alarm:read\"]"));
            // 角色互不越权：viewer 不含写权限，operator 不含 setting:manage
            assertFalse(stringQuery(st, "SELECT permissions FROM sys_role WHERE code = 'viewer'").contains("device:write"));
            assertFalse(stringQuery(st, "SELECT permissions FROM sys_role WHERE code = 'operator'").contains("setting:manage"));

            // 默认交易时段策略
            assertEquals(1, intQuery(st, "SELECT COUNT(*) FROM trade_policy WHERE id = 'default'"));
            String slotParamsJson = stringQuery(st, "SELECT slot_params FROM trade_policy WHERE id = 'default'");
            assertEquals(SlotParams.defaults(), SlotParams.fromJson(slotParamsJson));
            String tradingStart = stringQuery(st, "SELECT trading_start FROM trade_policy WHERE id = 'default'");
            String nightEnd = stringQuery(st, "SELECT night_end FROM trade_policy WHERE id = 'default'");
            assertEquals(LocalTime.of(9, 0), TradePolicy.parseTime(tradingStart, "trading_start"));
            assertEquals(LocalTime.of(6, 0), TradePolicy.parseTime(nightEnd, "night_end"));
            TradePolicy policy = new TradePolicy("default", "默认", TradePolicy.parseTime(tradingStart, "a"),
                    TradePolicy.parseTime(stringQuery(st, "SELECT trading_end FROM trade_policy WHERE id = 'default'"), "b"),
                    TradePolicy.parseTime(stringQuery(st, "SELECT post_close_end FROM trade_policy WHERE id = 'default'"), "c"),
                    TradePolicy.parseTime(stringQuery(st, "SELECT night_start FROM trade_policy WHERE id = 'default'"), "d"),
                    TradePolicy.parseTime(nightEnd, "e"), true, SlotParams.fromJson(slotParamsJson));
            assertEquals(120, policy.slotParams().intervalFor(com.netops.platform.core.schedule.TimeSlot.TRADING, true));

            // 系统设置：离线阈值 90 秒
            assertEquals("90000", stringQuery(st, "SELECT value FROM sys_setting WHERE \"key\" = 'offline.threshold.ms'"));
            assertTrue(intQuery(st, "SELECT COUNT(*) FROM schema_version_note WHERE version = '1'") == 1);
        }
    }

    @Test
    void deviceUniqueIndexIgnoresSoftDeletedRows() throws Exception {
        Flyway.configure().dataSource(url(), null, null).locations("classpath:db/migration").load().migrate();
        try (Connection c = DriverManager.getConnection(url()); Statement st = c.createStatement()) {
            st.executeUpdate("INSERT INTO site (id, code, name, created_at) VALUES ('s-01', 'SH-IDC-01', '上海自建机房', 0)");
            st.executeUpdate("INSERT INTO device (id, site_id, name, mgmt_ip, created_at) "
                    + "VALUES ('d-1', 's-01', '核心交换机-1', '10.10.0.1', 0)");

            // 同站点同管理 IP 的未删除设备冲突
            assertThrows(SQLException.class, () -> st.executeUpdate(
                    "INSERT INTO device (id, site_id, name, mgmt_ip, created_at) VALUES ('d-2', 's-01', '重复', '10.10.0.1', 0)"));

            // 软删除后允许重新纳管同一 IP
            st.executeUpdate("UPDATE device SET deleted_at = 100 WHERE id = 'd-1'");
            st.executeUpdate("INSERT INTO device (id, site_id, name, mgmt_ip, created_at) "
                    + "VALUES ('d-3', 's-01', '重录', '10.10.0.1', 0)");
            assertEquals(2, intQuery(st, "SELECT COUNT(*) FROM device"));
            assertEquals(1, intQuery(st, "SELECT COUNT(*) FROM device WHERE deleted_at IS NULL"));
        }
    }

    @Test
    void checkConstraintsRejectInvalidEnums() throws Exception {
        Flyway.configure().dataSource(url(), null, null).locations("classpath:db/migration").load().migrate();
        try (Connection c = DriverManager.getConnection(url()); Statement st = c.createStatement()) {
            // access_mode 只允许 direct / ssh_tunnel / ssh_exec
            assertThrows(SQLException.class, () -> st.executeUpdate(
                    "INSERT INTO site (id, code, name, access_mode, created_at) VALUES ('s-9', 'BAD', '非法', 'vpn', 0)"));
            // alarm_event 状态机状态受限
            assertThrows(SQLException.class, () -> st.executeUpdate(
                    "INSERT INTO alarm_event (id, site_id, state, first_at, last_at, dedup_key) "
                            + "VALUES ('a-1', 's-01', 'unknown', 0, 0, 'k')"));
            // 指标点幂等唯一键：同设备同指标同端口同时间只能有一条
            st.executeUpdate("INSERT INTO metric_point (device_id, metric, port_id, at, value) VALUES ('d-1', 'cpu_usage', 0, 1000, 37.5)");
            assertThrows(SQLException.class, () -> st.executeUpdate(
                    "INSERT INTO metric_point (device_id, metric, port_id, at, value) VALUES ('d-1', 'cpu_usage', 0, 1000, 38.0)"));
        }
    }

    private static int intQuery(Statement st, String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static String stringQuery(Statement st, String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }
}
