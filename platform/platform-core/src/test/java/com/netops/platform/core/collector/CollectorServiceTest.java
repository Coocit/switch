package com.netops.platform.core.collector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.netops.platform.core.common.ApiException;
import com.netops.platform.core.common.ErrorCodes;
import com.netops.platform.core.common.PageResult;
import com.netops.platform.core.security.Hashing;
import com.netops.platform.core.support.TestDatabase;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

class CollectorServiceTest {

    private static final long NOW = 1_800_000_000_000L;

    @TempDir
    Path dir;
    private JdbcTemplate jdbc;
    private CollectorService service;

    @BeforeEach
    void setUp() {
        jdbc = TestDatabase.open(dir, "collector.db");
        service = new CollectorService(jdbc, Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));
        TestDatabase.insertSite(jdbc, "s-01", "SH-IDC-01", "direct");
        TestDatabase.insertSite(jdbc, "s-02", "SZ-IDC-02", "direct");
    }

    private CollectorService.RegisterResult register(String siteCode, String token, String name) {
        return service.register(siteCode, token, "collector", name, "1.0.0", "linux/amd64", "{\"syslog\":true}", "10.0.0.5");
    }

    @Test
    void enrollTokenIsStoredHashedAndConsumedOnRegister() {
        CollectorService.EnrollToken token = service.createEnrollToken("s-01", "u-admin", 3_600_000L);
        assertTrue(token.token().startsWith("et_"), token.token());
        assertEquals(NOW + 3_600_000L, token.expiresAt());
        assertTrue(token.id().startsWith("et-"));

        Map<String, Object> row = jdbc.queryForMap("SELECT token_hash, used_at, expires_at FROM collector_token WHERE id = ?", token.id());
        assertEquals(Hashing.sha256Hex(token.token()), row.get("token_hash"));
        assertNotEquals(token.token(), row.get("token_hash"));
        assertNull(row.get("used_at"));

        CollectorService.RegisterResult result = register("SH-IDC-01", token.token(), "collector-sh");
        assertTrue(result.collectorId().startsWith("c-"));
        assertEquals("s-01", result.siteId());
        assertTrue(result.collectorToken().startsWith("ct_"));

        // 明文入库？不：库中只有 SHA-256
        Map<String, Object> collector = jdbc.queryForMap(
                "SELECT status, role, name, token_hash, capabilities, last_ip, enrolled_at FROM collector WHERE id = ?", result.collectorId());
        assertEquals("online", collector.get("status"));
        assertEquals("collector", collector.get("role"));
        assertEquals("collector-sh", collector.get("name"));
        assertEquals(Hashing.sha256Hex(result.collectorToken()), collector.get("token_hash"));
        assertNotEquals(result.collectorToken(), collector.get("token_hash"));
        assertEquals("{\"syslog\":true}", collector.get("capabilities"));
        assertEquals("10.0.0.5", collector.get("last_ip"));
        assertEquals(NOW, ((Number) collector.get("enrolled_at")).longValue());

        // 一次性令牌已被消费
        assertEquals(NOW, ((Number) jdbc.queryForObject("SELECT used_at FROM collector_token WHERE id = ?", Long.class, token.id())).longValue());

        // 同一令牌不能再次使用
        ApiException reuse = assertThrows(ApiException.class, () -> register("SH-IDC-01", token.token(), "second"));
        assertEquals(ErrorCodes.UNAUTHENTICATED, reuse.getCode());
        assertEquals(401, reuse.getHttpStatus());
    }

    @Test
    void registerRejectsInvalidSiteTokenRoleAndExpiredTokens() {
        CollectorService.EnrollToken token = service.createEnrollToken("s-01", "u-admin", 3_600_000L);

        // 站点编码不存在
        assertEquals(401, assertThrows(ApiException.class, () -> register("NO-SUCH", token.token(), "x")).getHttpStatus());
        // 令牌不存在
        assertEquals(401, assertThrows(ApiException.class, () -> register("SH-IDC-01", "et_bogus", "x")).getHttpStatus());
        // 令牌与站点不匹配
        assertEquals(401, assertThrows(ApiException.class, () -> register("SZ-IDC-02", token.token(), "x")).getHttpStatus());
        // 缺少参数 / 非法角色
        assertEquals(400, assertThrows(ApiException.class, () -> register(" ", token.token(), "x")).getHttpStatus());
        ApiException badRole = assertThrows(ApiException.class,
                () -> service.register("SH-IDC-01", token.token(), "probe", "x", "1", "a", null, null));
        assertEquals(ErrorCodes.VALIDATION_FAILED, badRole.getCode());

        // 过期令牌
        String expired = Hashing.randomToken("et");
        jdbc.update("INSERT INTO collector_token (id, site_id, token_hash, expires_at, created_at) VALUES ('et-1', 's-01', ?, ?, ?)",
                Hashing.sha256Hex(expired), NOW - 1, NOW - 1000);
        assertEquals(401, assertThrows(ApiException.class, () -> register("SH-IDC-01", expired, "x")).getHttpStatus());

        // 上面的失败尝试没有消费有效令牌，令牌仍可用
        CollectorService.RegisterResult ok = register("SH-IDC-01", token.token(), null);
        // 未提供名称时使用默认名称 role-siteCode
        assertEquals("collector-SH-IDC-01", service.findById(ok.collectorId()).orElseThrow().name());
    }

    @Test
    void authenticateChecksTokenAndRevocation() {
        CollectorService.EnrollToken token = service.createEnrollToken("s-01", "u-admin", 3_600_000L);
        CollectorService.RegisterResult result = register("SH-IDC-01", token.token(), "c1");

        assertTrue(service.authenticate(result.collectorId(), result.collectorToken()).isPresent());
        assertFalse(service.authenticate(result.collectorId(), result.collectorToken() + "x").isPresent());
        assertFalse(service.authenticate("c-unknown", result.collectorToken()).isPresent());
        assertFalse(service.authenticate(null, "x").isPresent());
        assertFalse(service.authenticate(result.collectorId(), " ").isPresent());

        // 吊销后不再通过认证
        jdbc.update("UPDATE collector SET revoked_at = ? WHERE id = ?", NOW, result.collectorId());
        assertTrue(service.authenticate(result.collectorId(), result.collectorToken()).isEmpty());
        assertFalse(service.heartbeat(result.collectorId(), "1.0.0", "STANDARD", 0, 0, null, null, NOW));
    }

    @Test
    void heartbeatUpdatesCollectorState() {
        CollectorService.EnrollToken token = service.createEnrollToken("s-01", "u-admin", 3_600_000L);
        CollectorService.RegisterResult result = register("SH-IDC-01", token.token(), "c1");

        assertTrue(service.heartbeat(result.collectorId(), "1.1.0", "STANDARD", 7, 2048, 120L, "10.0.0.9", NOW + 30_000L));
        CollectorInfo info = service.findById(result.collectorId()).orElseThrow();
        assertEquals("online", info.status());
        assertEquals(NOW + 30_000L, info.lastHeartbeatAt());
        assertEquals("1.1.0", info.version());
        assertEquals(7, info.queueCount());
        assertEquals(2048L, info.queueBytes());
        assertEquals(120L, info.clockSkewMs());
        // 心跳未提供的版本保持原值
        assertTrue(service.heartbeat(result.collectorId(), null, "STANDARD", 0, 0, null, null, NOW + 60_000L));
        assertEquals("1.1.0", service.findById(result.collectorId()).orElseThrow().version());
        assertFalse(service.heartbeat("c-unknown", "1", null, 0, 0, null, null, NOW));
    }

    @Test
    void marksStaleCollectorsOfflineButSkipsFreshAndRevoked() {
        CollectorService.EnrollToken t1 = service.createEnrollToken("s-01", "u-admin", 3_600_000L);
        CollectorService.EnrollToken t2 = service.createEnrollToken("s-02", "u-admin", 3_600_000L);
        CollectorService.EnrollToken t3 = service.createEnrollToken("s-02", "u-admin", 3_600_000L);
        String c1 = register("SH-IDC-01", t1.token(), "c1").collectorId();
        String c2 = register("SZ-IDC-02", t2.token(), "c2").collectorId();
        String c3 = register("SZ-IDC-02", t3.token(), "c3").collectorId();

        // c3 在扫描时刻之前刚上报心跳，保持在线
        long later = NOW + 100_000L;
        assertTrue(service.heartbeat(c3, "1.0.0", null, 0, 0, null, null, later));
        assertEquals(2, service.markStaleOffline(later, 90_000L)); // c1 与 c2 心跳停留在 NOW
        assertEquals("offline", service.findById(c1).orElseThrow().status());
        assertEquals("offline", service.findById(c2).orElseThrow().status());
        assertEquals("online", service.findById(c3).orElseThrow().status());

        // c3 心跳仍新鲜；再次扫描不重复计入
        assertEquals(0, service.markStaleOffline(later + 10_000L, 90_000L));
        assertEquals("online", service.findById(c3).orElseThrow().status());

        // 已吊销的采集器不参与离线扫描（c3 保持新鲜心跳，仅 c1 超时但已吊销）
        jdbc.update("UPDATE collector SET status = 'online', revoked_at = ? WHERE id = ?", later, c1);
        long muchLater = later + 200_000L;
        assertTrue(service.heartbeat(c3, "1.0.0", null, 0, 0, null, null, muchLater));
        assertEquals(0, service.markStaleOffline(muchLater, 90_000L));
        assertEquals("online", service.findById(c1).orElseThrow().status());
    }

    @Test
    void listRespectsSiteScopeAndPagination() {
        CollectorService.EnrollToken t1 = service.createEnrollToken("s-01", "u-admin", 3_600_000L);
        CollectorService.EnrollToken t2 = service.createEnrollToken("s-01", "u-admin", 3_600_000L);
        CollectorService.EnrollToken t3 = service.createEnrollToken("s-02", "u-admin", 3_600_000L);
        register("SH-IDC-01", t1.token(), "a");
        register("SH-IDC-01", t2.token(), "b");
        register("SZ-IDC-02", t3.token(), "c");

        assertEquals(3, service.list(null, 1, 20).total());
        PageResult<CollectorInfo> s01 = service.list(List.of("s-01"), 1, 20);
        assertEquals(2, s01.total());
        assertTrue(s01.items().stream().allMatch(c -> c.siteId().equals("s-01")));
        assertEquals(0, service.list(List.of(), 1, 20).total());
        PageResult<CollectorInfo> page2 = service.list(null, 2, 2);
        assertEquals(3, page2.total());
        assertEquals(1, page2.items().size());
        assertEquals(2, page2.page());
        assertEquals(2, page2.size());
        // 三个采集器注册后均为在线状态
        assertEquals(3L, service.countByStatus("online"));
        assertEquals(0L, service.countByStatus("offline"));

        ApiException missing = assertThrows(ApiException.class, () -> service.createEnrollToken("s-404", "u", 1000L));
        assertEquals(ErrorCodes.NOT_FOUND, missing.getCode());
        assertTrue(service.findById("c-404").isEmpty());
    }
}
