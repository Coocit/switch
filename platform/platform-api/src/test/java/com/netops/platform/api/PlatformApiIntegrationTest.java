package com.netops.platform.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.netops.platform.api.ws.EventWebSocketHandler;
import com.netops.platform.core.monitor.MonitorService;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * platform-api 端到端集成测试：真实启动 Spring Boot（随机端口、临时 SQLite 数据目录），
 * 通过 HTTP 与 WebSocket 覆盖认证、RBAC 与站点范围、API 令牌与限流、站点、设备、HA 组、拓扑、采集器注册与心跳、
 * 结果入库、告警状态机、审计、工具、WebSocket 推送与站点删除保护。
 *
 * <p>测试方法按顺序共享同一个应用上下文与数据库，后一步建立在前一步的数据之上；调度器关闭，由测试直接调用
 * {@link MonitorService#detectOffline(long)} 触发离线判定，避免依赖真实时钟与后台线程。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "netops.admin-password=Admin@12345",
        "netops.scheduler.enabled=false",
        "logging.level.root=WARN"
})
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PlatformApiIntegrationTest {

    private static final Path DATA_DIR;
    private static final Path WEB_DIR;

    static {
        try {
            DATA_DIR = Files.createTempDirectory("netops-api-it-");
            WEB_DIR = Files.createTempDirectory("netops-api-web-");
            Files.writeString(WEB_DIR.resolve("index.html"), "<!doctype html><html><body><div id=\"root\">NOP-WEB-SHELL</div></body></html>");
            Files.createDirectories(WEB_DIR.resolve("assets"));
            Files.writeString(WEB_DIR.resolve("assets/app-abc123.js"), "console.log('nop-asset');");
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("netops.data-dir", () -> DATA_DIR.toString());
        registry.add("netops.web.dir", () -> WEB_DIR.toString());
    }

    private static final String ADMIN_PASSWORD = "Admin@12345";
    private static final String USER_PASSWORD = "User@12345";
    private static final Set<String> SLOTS = Set.of("TRADING", "POST_CLOSE", "STANDARD", "NIGHT");

    @Autowired
    private TestRestTemplate rest;
    @Autowired
    private ObjectMapper mapper;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PasswordEncoder encoder;
    @Autowired
    private MonitorService monitor;
    @Autowired
    private EventWebSocketHandler wsHandler;
    @Autowired
    private com.netops.platform.core.tunnel.TunnelManager tunnelManager;

    // 跨用例共享的数据（按 @Order 顺序建立）
    private static String adminToken;
    private static String adminUserId;
    private static String siteA;
    private static String siteB;
    private static String deviceA1;
    private static String deviceA2;
    private static String deviceA3;
    private static String deviceB1;
    private static String haGroupId;
    private static String collectorId;
    private static String collectorToken;
    private static String viewerToken;
    private static String operatorToken;
    private static String designerToken;
    private static String viewerUserId;
    private static String operatorUserId;
    private static String designerUserId;
    private static long collectedClock;

    // ------------------------------------------------------------------
    // 请求辅助
    // ------------------------------------------------------------------

    /**
     * 默认的 HttpURLConnection 在流式 POST 收到 401 时会抛出 HttpRetryException 而不暴露响应，
     * 这里改用 JDK HttpClient 作为请求工厂，使 401/429 等错误响应可按统一响应体断言。
     */
    @BeforeEach
    void useJdkHttpClient() {
        rest.getRestTemplate().setRequestFactory(new JdkClientHttpRequestFactory());
    }

    private ResponseEntity<JsonNode> exchange(HttpMethod method, String path, String token, Object body) {
        return exchange(method, path, token, body, Map.of());
    }

    private ResponseEntity<JsonNode> exchange(HttpMethod method, String path, String token, Object body,
                                              Map<String, String> extraHeaders) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) {
            headers.setBearerAuth(token);
        }
        extraHeaders.forEach(headers::set);
        String json = null;
        if (body != null) {
            try {
                json = body instanceof String s ? s : mapper.writeValueAsString(body);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        return rest.exchange(path, method, new HttpEntity<>(json, headers), JsonNode.class);
    }

    private ResponseEntity<JsonNode> get(String path, String token) {
        return exchange(HttpMethod.GET, path, token, null);
    }

    private ResponseEntity<JsonNode> post(String path, String token, Object body) {
        return exchange(HttpMethod.POST, path, token, body);
    }

    private ResponseEntity<JsonNode> put(String path, String token, Object body) {
        return exchange(HttpMethod.PUT, path, token, body);
    }

    private ResponseEntity<JsonNode> delete(String path, String token) {
        return exchange(HttpMethod.DELETE, path, token, null);
    }

    private ObjectNode obj(Object... kv) {
        ObjectNode node = mapper.createObjectNode();
        for (int i = 0; i < kv.length; i += 2) {
            String key = (String) kv[i];
            Object v = kv[i + 1];
            if (v == null) {
                node.putNull(key);
            } else if (v instanceof String s) {
                node.put(key, s);
            } else if (v instanceof Integer n) {
                node.put(key, n);
            } else if (v instanceof Long n) {
                node.put(key, n);
            } else if (v instanceof Boolean b) {
                node.put(key, b);
            } else if (v instanceof Double d) {
                node.put(key, d);
            } else if (v instanceof JsonNode j) {
                node.set(key, j);
            } else {
                throw new IllegalArgumentException("不支持的 JSON 值类型：" + v.getClass());
            }
        }
        return node;
    }

    private ArrayNode arr(Object... items) {
        ArrayNode array = mapper.createArrayNode();
        for (Object item : items) {
            if (item instanceof String s) {
                array.add(s);
            } else if (item instanceof JsonNode j) {
                array.add(j);
            } else {
                throw new IllegalArgumentException("不支持的数组元素类型：" + item);
            }
        }
        return array;
    }

    private static void assertOk(ResponseEntity<JsonNode> r) {
        assertEquals(200, r.getStatusCode().value(), () -> "期望 200，实际响应：" + r.getBody());
        assertNotNull(r.getBody());
        assertEquals("OK", r.getBody().get("code").asText(), () -> "响应：" + r.getBody());
        assertFalse(r.getBody().get("traceId").asText().isBlank());
    }

    private static void assertError(ResponseEntity<JsonNode> r, int status, String code) {
        assertEquals(status, r.getStatusCode().value(), () -> "期望 HTTP " + status + "，实际响应：" + r.getBody());
        assertNotNull(r.getBody());
        assertEquals(code, r.getBody().get("code").asText(), () -> "响应：" + r.getBody());
        assertFalse(r.getBody().get("message").asText().isBlank());
        assertFalse(r.getBody().get("traceId").asText().isBlank());
    }

    private static JsonNode data(ResponseEntity<JsonNode> r) {
        return r.getBody().get("data");
    }

    private String admin() {
        assertNotNull(adminToken, "管理员令牌尚未获取");
        return adminToken;
    }

    private ResponseEntity<JsonNode> login(String username, String password) {
        return post("/api/v1/auth/login", null, obj("username", username, "password", password));
    }

    private String loginToken(String username, String password) {
        ResponseEntity<JsonNode> r = login(username, password);
        assertOk(r);
        return data(r).get("token").asText();
    }

    private long nextCollectedAt() {
        collectedClock = Math.max(collectedClock + 1000L, System.currentTimeMillis());
        return collectedClock;
    }

    // ------------------------------------------------------------------
    // 01 健康检查与公开端点
    // ------------------------------------------------------------------

    @Test
    @Order(1)
    void healthIsPublicAndReportsDatabaseUp() {
        ResponseEntity<JsonNode> r = get("/api/v1/health", null);
        assertOk(r);
        JsonNode d = data(r);
        assertEquals("0.1.0", d.get("version").asText());
        assertEquals("up", d.get("db").asText());
        assertTrue(d.get("serverTime").asLong() > 0);
        assertTrue(d.get("activeSlots").isObject());
        assertEquals(0, d.get("collectorsTotal").asInt());

        // 未传 X-Trace-Id 时生成 16 位十六进制并写入响应头
        String generated = r.getHeaders().getFirst("X-Trace-Id");
        assertNotNull(generated);
        assertTrue(generated.matches("[0-9a-f]{16}"), generated);
        assertEquals(generated, r.getBody().get("traceId").asText());

        // 合法 X-Trace-Id 原样沿用
        ResponseEntity<JsonNode> echo = exchange(HttpMethod.GET, "/api/v1/health", null, null,
                Map.of("X-Trace-Id", "my-trace-001"));
        assertOk(echo);
        assertEquals("my-trace-001", echo.getHeaders().getFirst("X-Trace-Id"));
        assertEquals("my-trace-001", echo.getBody().get("traceId").asText());

        // 非法 X-Trace-Id 被忽略并重新生成
        ResponseEntity<JsonNode> bad = exchange(HttpMethod.GET, "/api/v1/health", null, null,
                Map.of("X-Trace-Id", "bad trace!!"));
        assertOk(bad);
        assertTrue(bad.getHeaders().getFirst("X-Trace-Id").matches("[0-9a-f]{16}"));

        // 内部 ping 公开可访问
        ResponseEntity<JsonNode> ping = get("/internal/v1/ping", null);
        assertOk(ping);
        assertTrue(data(ping).get("ok").asBoolean());
        assertEquals("internal/v1", data(ping).get("protocol").asText());

        // OpenAPI 文档公开可访问
        ResponseEntity<String> docs = rest.getForEntity("/v3/api-docs", String.class);
        assertEquals(200, docs.getStatusCode().value());
        assertNotNull(docs.getBody());
        assertTrue(docs.getBody().contains("\"openapi\""));
    }

    // ------------------------------------------------------------------
    // 02 受保护接口的认证
    // ------------------------------------------------------------------

    @Test
    @Order(2)
    void protectedEndpointsRequireValidToken() {
        assertError(get("/api/v1/devices", null), 401, "NOP-2001");
        assertError(get("/api/v1/devices", "not.a.jwt"), 401, "NOP-2002");
        assertError(get("/api/v1/devices", "nop_does_not_exist"), 401, "NOP-2002");
        assertError(get("/api/v1/sites", ""), 401, "NOP-2001");

        // 非 Bearer 方案视为未携带令牌
        HttpHeaders headers = new HttpHeaders();
        headers.set("Authorization", "Basic YWRtaW46YWRtaW4=");
        ResponseEntity<JsonNode> basic = rest.exchange("/api/v1/devices", HttpMethod.GET,
                new HttpEntity<>(headers), JsonNode.class);
        assertError(basic, 401, "NOP-2001");

        // 内部接口不接受外部令牌以外的绕过：心跳无采集器头 → 401
        assertError(post("/internal/v1/heartbeat", null, obj()), 401, "NOP-2001");
    }

    // ------------------------------------------------------------------
    // 03 登录 / 当前用户 / 退出
    // ------------------------------------------------------------------

    @Test
    @Order(3)
    void adminLoginMeLogoutAndFailures() {
        // 未知用户与密码错误返回同一提示，不泄露账号是否存在
        ResponseEntity<JsonNode> unknown = login("nobody", "Whatever@123");
        assertError(unknown, 401, "NOP-2001");
        ResponseEntity<JsonNode> wrong = login("admin", "WrongPass@1");
        assertError(wrong, 401, "NOP-2001");
        assertEquals(unknown.getBody().get("message").asText(), wrong.getBody().get("message").asText());

        // 缺少密码 / 请求体为空
        assertError(post("/api/v1/auth/login", null, obj("username", "admin")), 400, "NOP-1001");
        assertError(post("/api/v1/auth/login", null, obj("username", "", "password", "x")), 400, "NOP-1001");
        assertError(exchange(HttpMethod.POST, "/api/v1/auth/login", null, null), 400, "NOP-1001");

        // 登录成功
        ResponseEntity<JsonNode> ok = login("admin", ADMIN_PASSWORD);
        assertOk(ok);
        JsonNode d = data(ok);
        adminToken = d.get("token").asText();
        assertEquals("Bearer", d.get("tokenType").asText());
        assertTrue(d.get("expiresAt").asLong() > System.currentTimeMillis());
        JsonNode user = d.get("user");
        adminUserId = user.get("id").asText();
        assertEquals("admin", user.get("username").asText());
        assertEquals("admin", user.get("roleCode").asText());
        assertTrue(user.get("allSites").asBoolean());
        assertEquals("jwt", user.get("authType").asText());
        assertTrue(user.get("permissions").size() >= 10);
        // 响应不含密码摘要
        assertFalse(ok.getBody().toString().contains("$2a$"));

        // 当前用户
        ResponseEntity<JsonNode> me = get("/api/v1/auth/me", adminToken);
        assertOk(me);
        assertEquals("admin", data(me).get("username").asText());
        assertEquals("jwt", data(me).get("authType").asText());

        // 登录信息落库
        Map<String, Object> row = jdbc.queryForMap("SELECT last_login_at, last_login_ip FROM sys_user WHERE id = ?", adminUserId);
        assertNotNull(row.get("last_login_at"));
        assertNotNull(row.get("last_login_ip"));

        // 退出（需要认证）
        assertOk(post("/api/v1/auth/logout", adminToken, null));
        assertError(post("/api/v1/auth/logout", null, null), 401, "NOP-2001");
        Integer logouts = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action = 'auth.logout' AND user_id = ?",
                Integer.class, adminUserId);
        assertTrue(logouts != null && logouts >= 1);

        // 未知接口（已认证）→ 404
        assertError(get("/api/v1/no-such-endpoint", adminToken), 404, "NOP-3001");

        // 审计中不出现明文密码
        List<String> auditTexts = jdbc.queryForList(
                "SELECT COALESCE(\"before\", '') || ' ' || COALESCE(\"after\", '') FROM audit_log", String.class);
        for (String text : auditTexts) {
            assertFalse(text.contains(ADMIN_PASSWORD));
            assertFalse(text.contains("WrongPass@1"));
        }
    }

    // ------------------------------------------------------------------
    // 04 登录 IP 名单
    // ------------------------------------------------------------------

    @Test
    @Order(4)
    void loginIpAllowListIsEnforced() {
        jdbc.update("INSERT INTO sys_login_ip_rule (id, cidr, user_id, enabled, note, created_at) "
                + "VALUES ('ipr-test-1', '203.0.113.0/24', NULL, 1, 'test', 0)");
        try {
            // 全局规则不允许本机地址 → 403 NOP-2102
            assertError(login("admin", ADMIN_PASSWORD), 403, "NOP-2102");

            // 经反向代理转发的合法来源地址放行（取 X-Forwarded-For 首值）
            ResponseEntity<JsonNode> allowed = exchange(HttpMethod.POST, "/api/v1/auth/login", null,
                    obj("username", "admin", "password", ADMIN_PASSWORD),
                    Map.of("X-Forwarded-For", "203.0.113.9, 10.0.0.1"));
            assertOk(allowed);

            // 专属规则优先于全局规则
            jdbc.update("INSERT INTO sys_login_ip_rule (id, cidr, user_id, enabled, note, created_at) "
                    + "VALUES ('ipr-test-2', '198.51.100.0/24', ?, 1, 'test', 0)", adminUserId);
            ResponseEntity<JsonNode> blockedByOwnRule = exchange(HttpMethod.POST, "/api/v1/auth/login", null,
                    obj("username", "admin", "password", ADMIN_PASSWORD),
                    Map.of("X-Forwarded-For", "203.0.113.9"));
            assertError(blockedByOwnRule, 403, "NOP-2102");
            ResponseEntity<JsonNode> allowedByOwnRule = exchange(HttpMethod.POST, "/api/v1/auth/login", null,
                    obj("username", "admin", "password", ADMIN_PASSWORD),
                    Map.of("X-Forwarded-For", "198.51.100.7"));
            assertOk(allowedByOwnRule);

            // 专属规则停用后回退到全局规则；全局规则删除后不限制
            jdbc.update("UPDATE sys_login_ip_rule SET enabled = 0 WHERE id = 'ipr-test-2'");
            assertError(login("admin", ADMIN_PASSWORD), 403, "NOP-2102");
            jdbc.update("DELETE FROM sys_login_ip_rule WHERE id = 'ipr-test-1'");
            assertOk(login("admin", ADMIN_PASSWORD));
        } finally {
            jdbc.update("DELETE FROM sys_login_ip_rule WHERE id IN ('ipr-test-1', 'ipr-test-2')");
        }
    }

    // ------------------------------------------------------------------
    // 05 站点 CRUD、校验与状态
    // ------------------------------------------------------------------

    @Test
    @Order(5)
    void siteCrudValidationAndStatus() {
        String t = admin();
        // 校验
        assertError(post("/api/v1/sites", t, obj("code", "x", "name", "编码过短")), 400, "NOP-1001");
        assertError(post("/api/v1/sites", t, obj("code", "bad code!", "name", "非法编码")), 400, "NOP-1001");
        assertError(post("/api/v1/sites", t, obj("code", "BAD-TZ", "name", "时区错误", "timezone", "Mars/Olympus")), 400, "NOP-1001");
        assertError(post("/api/v1/sites", t, obj("code", "BAD-TUNNEL", "name", "直连不可配隧道",
                "tunnel", obj("sshHost", "10.0.0.1", "sshUser", "tunnel"))), 400, "NOP-1001");
        assertError(post("/api/v1/sites", t, obj("code", "BAD-POLICY", "name", "策略不存在", "policyId", "nope")), 400, "NOP-1001");
        assertError(post("/api/v1/sites", t, obj("code", "BAD-MODE", "name", "模式错误", "accessMode", "vpn")), 400, "NOP-1001");
        assertError(post("/api/v1/sites", t, obj("code", "BAD-PORT", "name", "端口错误", "accessMode", "ssh_tunnel",
                "tunnel", obj("sshHost", "10.0.0.1", "sshUser", "tunnel", "sshPort", 70000))), 400, "NOP-1001");

        // 创建站点 A（直连）
        ResponseEntity<JsonNode> a = post("/api/v1/sites", t, obj("code", "SH-IDC-01", "name", "上海自建机房", "timezone", "Asia/Shanghai"));
        assertOk(a);
        JsonNode ad = data(a);
        siteA = ad.get("id").asText();
        assertTrue(siteA.startsWith("s-"));
        assertEquals("SH-IDC-01", ad.get("code").asText());
        assertEquals("direct", ad.get("accessMode").asText());
        assertEquals("CN-A", ad.get("calendarCode").asText());
        assertEquals("default", ad.get("policyId").asText());
        assertEquals("enabled", ad.get("status").asText());
        assertTrue(ad.get("tunnel").isNull());

        // 编码重复 → 409
        assertError(post("/api/v1/sites", t, obj("code", "SH-IDC-01", "name", "重复站点")), 409, "NOP-3101");

        // 创建站点 B（SSH 隧道）
        ResponseEntity<JsonNode> b = post("/api/v1/sites", t, obj("code", "SZ-IDC-02", "name", "深圳托管机房", "accessMode", "ssh_tunnel",
                "tunnel", obj("direction", "center_dials", "sshHost", "jumpserver-nat01", "sshPort", 20005, "sshUser", "tunnel",
                        "keyRef", "secret://tunnel/jump-ssh-key", "hostKeyFingerprint", "SHA256:abcdef",
                        "localBind", "127.0.0.1:18443", "remoteForward", "127.0.0.1:8443",
                        "keepaliveIntervalSec", 30, "keepaliveCountMax", 3)));
        assertOk(b);
        JsonNode bd = data(b);
        siteB = bd.get("id").asText();
        JsonNode tunnel = bd.get("tunnel");
        assertFalse(tunnel.isNull());
        assertTrue(tunnel.get("id").asText().startsWith("tn-"));
        assertEquals("center_dials", tunnel.get("direction").asText());
        assertEquals("jumpserver-nat01", tunnel.get("sshHost").asText());
        assertEquals(20005, tunnel.get("sshPort").asInt());
        assertEquals("secret://tunnel/jump-ssh-key", tunnel.get("keyRef").asText());
        assertTrue(tunnel.get("enabled").asBoolean());

        // 列表与关键字过滤
        ResponseEntity<JsonNode> list = get("/api/v1/sites", t);
        assertOk(list);
        assertEquals(2, data(list).get("total").asInt());
        ResponseEntity<JsonNode> kw = get("/api/v1/sites?keyword=深圳", t);
        assertOk(kw);
        assertEquals(1, data(kw).get("total").asInt());
        assertEquals(siteB, data(kw).get("items").get(0).get("id").asText());

        // 详情与 404
        assertOk(get("/api/v1/sites/" + siteA, t));
        assertError(get("/api/v1/sites/s-doesnotexist", t), 404, "NOP-3001");

        // 修改站点 A 名称
        ResponseEntity<JsonNode> updA = put("/api/v1/sites/" + siteA, t, obj("name", "上海自建机房（主）"));
        assertOk(updA);
        assertEquals("上海自建机房（主）", data(updA).get("name").asText());
        assertNotNull(data(updA).get("updatedAt").isNumber() ? data(updA).get("updatedAt") : null);

        // 站点 B 改为直连会移除隧道
        ResponseEntity<JsonNode> updB = put("/api/v1/sites/" + siteB, t, obj("accessMode", "direct"));
        assertOk(updB);
        assertTrue(data(updB).get("tunnel").isNull());
        // 直连模式下不允许再配隧道
        assertError(put("/api/v1/sites/" + siteB, t, obj("tunnel", obj("sshHost", "jumpserver-nat01", "sshUser", "tunnel"))),
                400, "NOP-1001");
        // 恢复为 SSH 隧道（使用默认绑定与保活参数）
        ResponseEntity<JsonNode> restoreB = put("/api/v1/sites/" + siteB, t, obj("accessMode", "ssh_tunnel",
                "tunnel", obj("sshHost", "jumpserver-nat01", "sshPort", 20005, "sshUser", "tunnel",
                        "keyRef", "secret://tunnel/jump-ssh-key")));
        assertOk(restoreB);
        JsonNode rt = data(restoreB).get("tunnel");
        assertFalse(rt.isNull());
        assertEquals("127.0.0.1:18443", rt.get("localBind").asText());
        assertEquals("127.0.0.1:8443", rt.get("remoteForward").asText());
        assertEquals(30, rt.get("keepaliveIntervalSec").asInt());
        assertEquals(3, rt.get("keepaliveCountMax").asInt());

        // 站点 A 状态
        ResponseEntity<JsonNode> st = get("/api/v1/sites/" + siteA + "/status", t);
        assertOk(st);
        JsonNode sd = data(st);
        assertEquals(siteA, sd.get("siteId").asText());
        assertEquals("SH-IDC-01", sd.get("siteCode").asText());
        assertTrue(SLOTS.contains(sd.get("slot").asText()), sd.get("slot").asText());
        assertFalse(sd.get("slotLabel").asText().isBlank());
        assertTrue(sd.get("protectedSlot").isBoolean());
        assertTrue(sd.get("nextSwitchAt").asLong() > 0);
        assertTrue(sd.get("tradingDay").isBoolean());
        assertEquals("default", sd.get("policyId").asText());
        assertFalse(sd.get("policyVersion").asText().isBlank());
        assertEquals("none", sd.get("collectors").get("status").asText());
        assertEquals(0, sd.get("collectors").get("total").asInt());
        assertEquals(0, sd.get("devices").get("total").asInt());
        assertTrue(sd.get("tunnel").isNull());
        assertTrue(sd.get("serverTime").asLong() > 0);

        // 站点 B 状态含隧道
        ResponseEntity<JsonNode> stB = get("/api/v1/sites/" + siteB + "/status", t);
        assertOk(stB);
        assertEquals("ssh_tunnel", data(stB).get("accessMode").asText());
        assertEquals("jumpserver-nat01", data(stB).get("tunnel").get("sshHost").asText());

        // 一次性采集器注册令牌
        ResponseEntity<JsonNode> et = post("/api/v1/sites/" + siteA + "/collector-token", t, obj("ttlSeconds", 600));
        assertOk(et);
        JsonNode etd = data(et);
        assertTrue(etd.get("token").asText().startsWith("et_"));
        assertEquals(siteA, etd.get("siteId").asText());
        assertTrue(etd.get("expiresAt").asLong() > System.currentTimeMillis());
        assertError(post("/api/v1/sites/" + siteA + "/collector-token", t, obj("ttlSeconds", 10)), 400, "NOP-1001");
        assertError(post("/api/v1/sites/s-nope/collector-token", t, null), 404, "NOP-3001");
    }

    // ------------------------------------------------------------------
    // 06 API 令牌生命周期、权限范围与限流
    // ------------------------------------------------------------------

    @Test
    @Order(6)
    void apiTokenLifecycleScopesAndRateLimit() {
        String t = admin();
        // 校验
        assertError(post("/api/v1/tokens", t, obj("name", "x", "scopes", arr("root:all"))), 400, "NOP-1001");
        assertError(post("/api/v1/tokens", t, obj("name", "x", "qpsLimit", 0)), 400, "NOP-1001");
        assertError(post("/api/v1/tokens", t, obj("name", "x", "qpsLimit", 10001)), 400, "NOP-1001");
        assertError(post("/api/v1/tokens", t, obj("name", "x", "expiresAt", System.currentTimeMillis() - 1000)), 400, "NOP-1001");
        assertError(post("/api/v1/tokens", t, obj("name", "")), 400, "NOP-1001");

        // 创建（默认权限范围）
        ResponseEntity<JsonNode> created = post("/api/v1/tokens", t, obj("name", "ci-readonly"));
        assertOk(created);
        JsonNode cd = data(created);
        String plaintext = cd.get("token").asText();
        String tokenId = cd.get("id").asText();
        assertTrue(tokenId.startsWith("t-"));
        assertTrue(plaintext.startsWith("nop_"));
        assertEquals(10, cd.get("qpsLimit").asInt());
        assertEquals(3, cd.get("scopes").size());

        // 列表不回显明文与摘要
        ResponseEntity<JsonNode> list = get("/api/v1/tokens", t);
        assertOk(list);
        String listText = list.getBody().toString();
        assertFalse(listText.contains(plaintext));
        assertFalse(listText.contains("tokenHash"));
        assertFalse(listText.contains("token_hash"));
        Map<String, Object> dbRow = jdbc.queryForMap("SELECT token_hash FROM api_token WHERE id = ?", tokenId);
        String hash = (String) dbRow.get("token_hash");
        assertEquals(64, hash.length());
        assertNotEquals(plaintext, hash);
        assertFalse(hash.contains(plaintext));

        // 使用令牌访问
        assertOk(get("/api/v1/devices", plaintext));
        ResponseEntity<JsonNode> me = get("/api/v1/auth/me", plaintext);
        assertOk(me);
        assertEquals("api_token", data(me).get("authType").asText());
        assertEquals("token:ci-readonly", data(me).get("username").asText());
        assertTrue(data(me).get("allSites").asBoolean());
        // 默认范围不含 device:write
        assertError(post("/api/v1/devices", plaintext, obj("siteId", siteA, "name", "x", "mgmtIp", "10.9.9.9")), 403, "NOP-2101");
        // 审计不含明文
        String after = jdbc.queryForObject("SELECT \"after\" FROM audit_log WHERE action = 'token.create' AND object_id = ?",
                String.class, tokenId);
        assertNotNull(after);
        assertFalse(after.contains(plaintext));

        // 仅 alarm:read 的令牌
        ResponseEntity<JsonNode> alarmTok = post("/api/v1/tokens", t, obj("name", "alarm-only", "scopes", arr("alarm:read")));
        assertOk(alarmTok);
        String alarmPlain = data(alarmTok).get("token").asText();
        String alarmTokenId = data(alarmTok).get("id").asText();
        assertOk(get("/api/v1/alarms", alarmPlain));
        assertError(get("/api/v1/devices", alarmPlain), 403, "NOP-2101");

        // qpsLimit=1：突发 1 次后立即触发限流并返回 Retry-After
        ResponseEntity<JsonNode> slow = post("/api/v1/tokens", t, obj("name", "qps-one", "qpsLimit", 1));
        assertOk(slow);
        String slowPlain = data(slow).get("token").asText();
        assertOk(get("/api/v1/alarms", slowPlain));
        ResponseEntity<JsonNode> limited = get("/api/v1/alarms", slowPlain);
        assertError(limited, 429, "NOP-4001");
        String retryAfter = limited.getHeaders().getFirst("Retry-After");
        assertNotNull(retryAfter);
        assertTrue(Long.parseLong(retryAfter) >= 1);

        // 吊销（幂等）与吊销后失效
        ResponseEntity<JsonNode> revoked = delete("/api/v1/tokens/" + tokenId, t);
        assertOk(revoked);
        assertFalse(data(revoked).get("revokedAt").isNull());
        assertOk(delete("/api/v1/tokens/" + tokenId, t));
        assertError(get("/api/v1/devices", plaintext), 401, "NOP-2002");
        assertError(delete("/api/v1/tokens/t-nope", t), 404, "NOP-3001");

        // 过期令牌失效
        jdbc.update("UPDATE api_token SET expires_at = 1 WHERE id = ?", alarmTokenId);
        assertError(get("/api/v1/alarms", alarmPlain), 401, "NOP-2002");
    }

    // ------------------------------------------------------------------
    // 07 设备台账、导入、端口与指标校验
    // ------------------------------------------------------------------

    @Test
    @Order(7)
    void deviceCrudImportAndValidation() {
        String t = admin();
        // 校验
        assertError(post("/api/v1/devices", t, obj("siteId", "s-nope", "name", "x", "mgmtIp", "10.1.1.1")), 404, "NOP-3001");
        assertError(post("/api/v1/devices", t, obj("siteId", siteA, "name", "x", "mgmtIp", "not-an-ip")), 400, "NOP-1001");
        assertError(post("/api/v1/devices", t, obj("siteId", siteA, "name", "x", "mgmtIp", "10.1.1.1",
                "credentialRef", "public-community-plaintext")), 400, "NOP-1001");
        assertError(post("/api/v1/devices", t, obj("siteId", siteA, "name", "x", "mgmtIp", "10.1.1.1",
                "profileCode", "no-such-profile")), 400, "NOP-1001");
        assertError(post("/api/v1/devices", t, obj("siteId", siteA, "name", "x", "mgmtIp", "10.1.1.1",
                "category", "weird")), 400, "NOP-1001");
        assertError(post("/api/v1/devices", t, obj("siteId", siteA, "name", "x", "mgmtIp", "10.1.1.1",
                "snmpVersion", "v4")), 400, "NOP-1001");
        assertError(post("/api/v1/devices", t, obj("siteId", siteA, "name", "x", "mgmtIp", "10.1.1.1",
                "haRole", "primary")), 400, "NOP-1001");
        assertError(post("/api/v1/devices", t, obj("siteId", siteA, "name", "", "mgmtIp", "10.1.1.1")), 400, "NOP-1001");

        // 新建设备 A1（通用 Profile 核心交换机）
        ResponseEntity<JsonNode> r1 = post("/api/v1/devices", t, obj("siteId", siteA, "name", "核心交换机-01", "mgmtIp", "10.10.0.1",
                "vendor", "Huawei", "model", "S5735", "snmpVersion", "v2c", "credentialRef", "secret://snmp/sh-idc-01",
                "critical", true));
        assertOk(r1);
        JsonNode d1 = data(r1);
        deviceA1 = d1.get("id").asText();
        assertTrue(deviceA1.startsWith("d-"));
        assertEquals(siteA, d1.get("siteId").asText());
        assertEquals("generic-snmp", d1.get("effectiveProfile").asText());
        assertEquals("network", d1.get("category").asText());
        assertTrue(d1.get("credentialConfigured").asBoolean());
        assertTrue(d1.get("critical").asBoolean());
        assertTrue(d1.get("enabled").asBoolean());
        assertTrue(d1.get("lastSeenAt").isNull());
        assertTrue(d1.get("lastStatus").isNull());
        assertEquals("secret://snmp/sh-idc-01", d1.get("credentialRef").asText());

        // 同站点 IP 重复 → 409
        assertError(post("/api/v1/devices", t, obj("siteId", siteA, "name", "重复", "mgmtIp", "10.10.0.1")), 409, "NOP-3101");

        // 另一站点允许相同 IP
        ResponseEntity<JsonNode> b1 = post("/api/v1/devices", t, obj("siteId", siteB, "name", "深圳核心-01", "mgmtIp", "10.20.0.1"));
        assertOk(b1);
        deviceB1 = data(b1).get("id").asText();
        assertOk(post("/api/v1/devices", t, obj("siteId", siteB, "name", "深圳同 IP 设备", "mgmtIp", "10.10.0.1")));

        // 站点 A 再建两台设备（供 HA 组使用）
        ResponseEntity<JsonNode> r2 = post("/api/v1/devices", t, obj("siteId", siteA, "name", "防火墙-02", "mgmtIp", "10.10.0.2",
                "model", "S5735"));
        assertOk(r2);
        deviceA2 = data(r2).get("id").asText();
        ResponseEntity<JsonNode> r3 = post("/api/v1/devices", t, obj("siteId", siteA, "name", "防火墙-03", "mgmtIp", "10.10.0.3",
                "model", "S5735"));
        assertOk(r3);
        deviceA3 = data(r3).get("id").asText();

        // 列表与过滤
        ResponseEntity<JsonNode> list = get("/api/v1/devices?siteId=" + siteA, t);
        assertOk(list);
        assertEquals(3, data(list).get("total").asInt());
        assertEquals(3, data(list).get("items").size());
        ResponseEntity<JsonNode> kw = get("/api/v1/devices?keyword=核心&siteId=" + siteA, t);
        assertOk(kw);
        assertEquals(1, data(kw).get("total").asInt());
        ResponseEntity<JsonNode> unknown = get("/api/v1/devices?status=unknown&siteId=" + siteA, t);
        assertOk(unknown);
        assertEquals(3, data(unknown).get("total").asInt());
        assertError(get("/api/v1/devices?status=broken", t), 400, "NOP-1001");
        assertError(get("/api/v1/devices?category=xxx", t), 400, "NOP-1001");

        // 分页
        ResponseEntity<JsonNode> page = get("/api/v1/devices?siteId=" + siteA + "&page=2&size=2", t);
        assertOk(page);
        assertEquals(3, data(page).get("total").asInt());
        assertEquals(1, data(page).get("items").size());
        assertEquals(2, data(page).get("page").asInt());
        assertEquals(2, data(page).get("size").asInt());

        // 修改：名称、清空 vendor（空字符串转为 null）、IP 冲突、禁止改站点
        ResponseEntity<JsonNode> upd = put("/api/v1/devices/" + deviceA1, t, obj("name", "核心交换机-01改", "vendor", ""));
        assertOk(upd);
        assertEquals("核心交换机-01改", data(upd).get("name").asText());
        assertTrue(data(upd).get("vendor").isNull());
        assertError(put("/api/v1/devices/" + deviceA1, t, obj("mgmtIp", "10.10.0.2")), 409, "NOP-3101");
        assertError(put("/api/v1/devices/" + deviceA1, t, obj("siteId", siteB)), 400, "NOP-1001");

        // 详情与 404
        assertOk(get("/api/v1/devices/" + deviceA1, t));
        assertError(get("/api/v1/devices/d-nope", t), 404, "NOP-3001");

        // 导入：空列表
        assertError(post("/api/v1/devices/import", t, obj("siteId", siteA, "items", arr())), 400, "NOP-1001");
        assertError(post("/api/v1/devices/import", t, obj("siteId", siteA)), 400, "NOP-1001");
        assertError(post("/api/v1/devices/import", t, obj("siteId", "s-nope", "items", arr(obj("mgmtIp", "10.10.0.90")))), 404, "NOP-3001");

        // 预检（dryRun）：1 条可导入、1 条重复、1 条非法 IP
        ObjectNode importReq = obj("siteId", siteA, "dryRun", true, "items", arr(
                obj("mgmtIp", "10.10.0.50", "model", "S5735"),
                obj("name", "重复设备", "mgmtIp", "10.10.0.1"),
                obj("mgmtIp", "999.1.1.1")));
        ResponseEntity<JsonNode> dry = post("/api/v1/devices/import", t, importReq);
        assertOk(dry);
        JsonNode dd = data(dry);
        assertTrue(dd.get("dryRun").asBoolean());
        assertEquals(3, dd.get("total").asInt());
        assertEquals(1, dd.get("valid").asInt());
        assertEquals(0, dd.get("created").asInt());
        assertEquals(2, dd.get("skipped").asInt());
        JsonNode errs = dd.get("errors");
        assertEquals(2, errs.size());
        assertEquals(1, errs.get(0).get("index").asInt());
        assertEquals("DUPLICATE", errs.get(0).get("code").asText());
        assertEquals("10.10.0.1", errs.get(0).get("mgmtIp").asText());
        assertEquals(2, errs.get(1).get("index").asInt());
        assertEquals("NOP-1001", errs.get(1).get("code").asText());
        assertEquals(3, get("/api/v1/devices?siteId=" + siteA, t).getBody().get("data").get("total").asInt());

        // 正式导入
        importReq.put("dryRun", false);
        ResponseEntity<JsonNode> real = post("/api/v1/devices/import", t, importReq);
        assertOk(real);
        assertEquals(1, data(real).get("created").asInt());
        assertEquals(1, data(real).get("valid").asInt());
        assertEquals(2, data(real).get("skipped").asInt());
        assertEquals(4, get("/api/v1/devices?siteId=" + siteA, t).getBody().get("data").get("total").asInt());

        // 未填名称时使用管理 IP
        ResponseEntity<JsonNode> imported = get("/api/v1/devices?siteId=" + siteA + "&keyword=10.10.0.50", t);
        assertOk(imported);
        assertEquals(1, data(imported).get("total").asInt());
        JsonNode impItem = data(imported).get("items").get(0);
        assertEquals("10.10.0.50", impItem.get("name").asText());
        String importedId = impItem.get("id").asText();

        // 同批次内重复 IP 第二条标记为 DUPLICATE
        ResponseEntity<JsonNode> batchDup = post("/api/v1/devices/import", t, obj("siteId", siteA, "dryRun", true, "items", arr(
                obj("mgmtIp", "10.10.0.60"), obj("mgmtIp", "10.10.0.60"))));
        assertOk(batchDup);
        assertEquals(1, data(batchDup).get("valid").asInt());
        assertEquals(1, data(batchDup).get("skipped").asInt());
        assertEquals("DUPLICATE", data(batchDup).get("errors").get(0).get("code").asText());
        assertEquals(1, data(batchDup).get("errors").get(0).get("index").asInt());

        // 软删除后释放 IP，可立即重建
        assertOk(delete("/api/v1/devices/" + importedId, t));
        assertError(get("/api/v1/devices/" + importedId, t), 404, "NOP-3001");
        ResponseEntity<JsonNode> recreated = post("/api/v1/devices", t, obj("siteId", siteA, "name", "重建设备", "mgmtIp", "10.10.0.50"));
        assertOk(recreated);
        assertNotEquals(importedId, data(recreated).get("id").asText());
    }

    // ------------------------------------------------------------------
    // 08 HA 组
    // ------------------------------------------------------------------

    @Test
    @Order(8)
    void haGroupLifecycle() {
        String t = admin();
        // 校验：主设备必须是成员、成员必须存在且属于同站点
        assertError(post("/api/v1/ha-groups", t, obj("siteId", siteA, "name", "HA-错误", "primaryDeviceId", deviceA2,
                "memberDeviceIds", arr(deviceA3))), 400, "NOP-1001");
        assertError(post("/api/v1/ha-groups", t, obj("siteId", siteA, "name", "HA-错误",
                "memberDeviceIds", arr("d-nope"))), 400, "NOP-1001");
        assertError(post("/api/v1/ha-groups", t, obj("siteId", siteA, "name", "HA-错误",
                "memberDeviceIds", arr(deviceB1))), 400, "NOP-1001");
        assertError(post("/api/v1/ha-groups", t, obj("siteId", "s-nope", "name", "HA-错误")), 404, "NOP-3001");

        // 创建（显式指定主设备，成员顺序无关）
        ResponseEntity<JsonNode> r = post("/api/v1/ha-groups", t, obj("siteId", siteA, "name", "防火墙 HA 组", "vendor", "Huawei",
                "primaryDeviceId", deviceA2, "memberDeviceIds", arr(deviceA3, deviceA2)));
        assertOk(r);
        JsonNode g = data(r);
        haGroupId = g.get("id").asText();
        assertTrue(haGroupId.startsWith("h-"));
        assertEquals(2, g.get("memberCount").asInt());
        assertEquals(deviceA2, g.get("primaryDeviceId").asText());
        JsonNode members = g.get("members");
        assertEquals(2, members.size());
        assertEquals(deviceA2, members.get(0).get("id").asText());
        assertEquals("primary", members.get(0).get("haRole").asText());
        assertEquals(deviceA3, members.get(1).get("id").asText());
        assertEquals("secondary", members.get(1).get("haRole").asText());

        // 设备台账同步反映 HA 组与角色
        ResponseEntity<JsonNode> d2 = get("/api/v1/devices/" + deviceA2, t);
        assertOk(d2);
        assertEquals(haGroupId, data(d2).get("haGroupId").asText());
        assertEquals("primary", data(d2).get("haRole").asText());
        ResponseEntity<JsonNode> d3 = get("/api/v1/devices/" + deviceA3, t);
        assertEquals("secondary", data(d3).get("haRole").asText());

        // 按 HA 组过滤设备
        ResponseEntity<JsonNode> filtered = get("/api/v1/devices?haGroupId=" + haGroupId, t);
        assertOk(filtered);
        assertEquals(2, data(filtered).get("total").asInt());

        // 列表与详情
        ResponseEntity<JsonNode> list = get("/api/v1/ha-groups?siteId=" + siteA, t);
        assertOk(list);
        assertEquals(1, data(list).get("total").asInt());
        assertEquals(2, data(list).get("items").get(0).get("memberCount").asInt());
        ResponseEntity<JsonNode> detail = get("/api/v1/ha-groups/" + haGroupId, t);
        assertOk(detail);
        assertEquals(2, data(detail).get("members").size());
        assertTrue(data(detail).get("roleEvents").isArray());
        assertError(get("/api/v1/ha-groups/h-nope", t), 404, "NOP-3001");

        // 移出 HA 组：haRole 一并清空
        ResponseEntity<JsonNode> removed = put("/api/v1/devices/" + deviceA3, t, obj("haGroupId", ""));
        assertOk(removed);
        assertTrue(data(removed).get("haGroupId").isNull());
        assertTrue(data(removed).get("haRole").isNull());

        // 重新加入并指定备机角色
        ResponseEntity<JsonNode> readd = put("/api/v1/devices/" + deviceA3, t,
                obj("haGroupId", haGroupId, "haRole", "secondary"));
        assertOk(readd);
        assertEquals(haGroupId, data(readd).get("haGroupId").asText());
        assertEquals("secondary", data(readd).get("haRole").asText());

        // 不在 HA 组的设备单独指定 haRole → 400
        assertError(put("/api/v1/devices/" + deviceB1, t, obj("haRole", "primary")), 400, "NOP-1001");
        // 引用不存在的 HA 组 → 400
        assertError(put("/api/v1/devices/" + deviceB1, t, obj("haGroupId", "h-nope", "haRole", "primary")), 400, "NOP-1001");
    }

    // ------------------------------------------------------------------
    // 09 拓扑节点与连线
    // ------------------------------------------------------------------

    @Test
    @Order(9)
    void topologyNodesLinksAndEvents() {
        String t = admin();
        assertError(get("/api/v1/topology", t), 400, "NOP-1001");
        assertError(get("/api/v1/topology?siteId=s-nope", t), 404, "NOP-3001");

        ResponseEntity<JsonNode> topo = get("/api/v1/topology?siteId=" + siteA, t);
        assertOk(topo);
        JsonNode td = data(topo);
        assertEquals(siteA, td.get("siteId").asText());
        assertTrue(td.get("generatedAt").asLong() > 0);
        JsonNode nodes = td.get("nodes");
        assertEquals(4, nodes.size());
        assertTrue(td.get("areas").isArray());
        JsonNode node1 = null;
        for (JsonNode n : nodes) {
            if (deviceA1.equals(n.get("deviceId").asText())) {
                node1 = n;
            }
        }
        assertNotNull(node1);
        assertEquals("10.10.0.1", node1.get("mgmtIp").asText());
        assertFalse(node1.get("positioned").asBoolean());

        // 保存节点坐标
        ResponseEntity<JsonNode> pos = put("/api/v1/topology/nodes/" + deviceA1, t,
                obj("x", 120.5, "y", 80, "layer", 1, "style", "core"));
        assertOk(pos);
        JsonNode pd = data(pos);
        assertEquals(deviceA1, pd.get("deviceId").asText());
        assertEquals(120.5, pd.get("x").asDouble());
        assertEquals(80.0, pd.get("y").asDouble());
        assertEquals(1, pd.get("layer").asInt());
        assertEquals("core", pd.get("style").asText());
        assertTrue(pd.get("positioned").asBoolean());

        // 重新读取可见坐标
        ResponseEntity<JsonNode> topo2 = get("/api/v1/topology?siteId=" + siteA, t);
        JsonNode again = null;
        for (JsonNode n : data(topo2).get("nodes")) {
            if (deviceA1.equals(n.get("deviceId").asText())) {
                again = n;
            }
        }
        assertNotNull(again);
        assertTrue(again.get("positioned").asBoolean());
        assertEquals(120.5, again.get("x").asDouble());

        assertError(put("/api/v1/topology/nodes/" + deviceA1, t, obj("x", 1)), 400, "NOP-1001");
        assertError(put("/api/v1/topology/nodes/d-nope", t, obj("x", 1, "y", 2)), 404, "NOP-3001");

        // 连线校验
        assertError(post("/api/v1/topology/links", t, obj("siteId", siteA, "srcDeviceId", deviceA1,
                "dstDeviceId", deviceA1)), 400, "NOP-1001");
        assertError(post("/api/v1/topology/links", t, obj("siteId", siteA, "srcDeviceId", deviceA1,
                "dstDeviceId", deviceB1)), 400, "NOP-1001");
        assertError(post("/api/v1/topology/links", t, obj("siteId", siteA, "srcDeviceId", deviceA1,
                "dstDeviceId", "d-nope")), 400, "NOP-1001");

        // 新建连线
        ResponseEntity<JsonNode> link = post("/api/v1/topology/links", t, obj("siteId", siteA,
                "srcDeviceId", deviceA1, "srcPort", "GE0/0/1", "dstDeviceId", deviceA2, "dstPort", "GE0/0/24"));
        assertOk(link);
        JsonNode ld = data(link);
        String linkId = ld.get("id").asText();
        assertTrue(linkId.startsWith("l-"));
        assertEquals(siteA, ld.get("siteId").asText());
        assertEquals(deviceA1, ld.get("srcDeviceId").asText());
        assertEquals("GE0/0/1", ld.get("srcPort").asText());
        assertEquals(deviceA2, ld.get("dstDeviceId").asText());
        assertEquals("GE0/0/24", ld.get("dstPort").asText());
        assertEquals("manual", ld.get("discoverMethod").asText());
        assertEquals("active", ld.get("status").asText());

        // 修改连线
        ResponseEntity<JsonNode> upd = put("/api/v1/topology/links/" + linkId, t, obj("status", "inactive", "dstPort", "GE0/0/23"));
        assertOk(upd);
        assertEquals("inactive", data(upd).get("status").asText());
        assertEquals("GE0/0/23", data(upd).get("dstPort").asText());
        assertEquals("GE0/0/1", data(upd).get("srcPort").asText());
        assertError(put("/api/v1/topology/links/" + linkId, t, obj("status", "broken")), 400, "NOP-1001");

        // 拓扑中包含该连线
        ResponseEntity<JsonNode> topo3 = get("/api/v1/topology?siteId=" + siteA, t);
        assertEquals(1, data(topo3).get("links").size());
        assertEquals(linkId, data(topo3).get("links").get(0).get("id").asText());

        // 删除连线（再删 404）
        assertOk(delete("/api/v1/topology/links/" + linkId, t));
        assertError(delete("/api/v1/topology/links/" + linkId, t), 404, "NOP-3001");
        assertEquals(0, data(get("/api/v1/topology?siteId=" + siteA, t)).get("links").size());
    }

    // ------------------------------------------------------------------
    // 10 采集器注册、心跳与列表
    // ------------------------------------------------------------------

    @Test
    @Order(10)
    void collectorRegistrationHeartbeatAndList() {
        String t = admin();
        ResponseEntity<JsonNode> et = post("/api/v1/sites/" + siteA + "/collector-token", t, obj("ttlSeconds", 600));
        assertOk(et);
        String enroll = data(et).get("token").asText();

        // 注册校验：缺少字段 400；错误令牌或未知站点编码统一 401
        assertError(post("/internal/v1/register", null, obj("siteCode", "SH-IDC-01")), 400, "NOP-1001");
        assertError(post("/internal/v1/register", null, obj("siteCode", "SH-IDC-01", "enrollToken", "et_wrong")), 401, "NOP-2001");
        assertError(post("/internal/v1/register", null, obj("siteCode", "NO-SUCH-SITE", "enrollToken", enroll)), 401, "NOP-2001");
        assertError(post("/internal/v1/register", null, obj("siteCode", "SH-IDC-01", "enrollToken", enroll,
                "role", "unknown-role")), 400, "NOP-1001");

        // 正常注册
        ResponseEntity<JsonNode> reg = post("/internal/v1/register", null, obj("siteCode", "SH-IDC-01", "enrollToken", enroll,
                "role", "collector", "name", "edge-sh-01", "version", "0.1.0", "arch", "amd64",
                "capabilities", obj("snmp", true)));
        assertOk(reg);
        JsonNode rd = data(reg);
        collectorId = rd.get("collectorId").asText();
        collectorToken = rd.get("collectorToken").asText();
        assertTrue(collectorId.startsWith("c-"));
        assertTrue(collectorToken.startsWith("ct_"));
        assertEquals(siteA, rd.get("siteId").asText());
        assertEquals(30, rd.get("heartbeatIntervalSec").asInt());

        // 注册令牌一次性
        assertError(post("/internal/v1/register", null, obj("siteCode", "SH-IDC-01", "enrollToken", enroll)), 401, "NOP-2001");

        // 心跳鉴权：无头 / 错误令牌 → 401
        assertError(post("/internal/v1/heartbeat", null, obj()), 401, "NOP-2001");
        assertError(exchange(HttpMethod.POST, "/internal/v1/heartbeat", null, obj(),
                Map.of("X-Collector-Id", collectorId, "X-Collector-Token", "ct_wrong")), 401, "NOP-2001");

        // 正常心跳
        ResponseEntity<JsonNode> hb = exchange(HttpMethod.POST, "/internal/v1/heartbeat", null,
                obj("version", "0.1.0", "slot", "STANDARD", "queue", obj("count", 0, "bytes", 0),
                        "clientTimeMs", System.currentTimeMillis()),
                Map.of("X-Collector-Id", collectorId, "X-Collector-Token", collectorToken));
        assertOk(hb);
        JsonNode hd = data(hb);
        assertTrue(hd.get("ok").asBoolean());
        assertTrue(hd.get("serverTime").asLong() > 0);
        assertFalse(hd.get("policyVersion").asText().isBlank());
        JsonNode policy = hd.get("policy");
        assertTrue(SLOTS.contains(policy.get("slot").asText()), policy.get("slot").asText());
        assertTrue(policy.get("nextSwitchAt").asLong() > 0);
        assertTrue(policy.get("tradingDay").isBoolean());
        assertTrue(policy.get("slotParams").isObject());
        JsonNode jobs = hd.get("jobs");
        assertTrue(jobs.isArray());
        assertEquals(hd.get("pendingJobs").asInt(), jobs.size());
        JsonNode job1 = null;
        for (JsonNode j : jobs) {
            if (deviceA1.equals(j.get("deviceId").asText())) {
                job1 = j;
            }
        }
        assertNotNull(job1, "心跳下发的作业应包含站点 A 的设备");
        assertEquals("job/v0", job1.get("protocol").asText());
        assertEquals("j-" + deviceA1, job1.get("jobId").asText());
        assertEquals(siteA, job1.get("siteId").asText());
        assertEquals("10.10.0.1", job1.get("target").asText());
        assertEquals("secret://snmp/sh-idc-01", job1.get("credentialRef").asText());
        assertTrue(job1.get("ops").isArray());
        assertTrue(job1.get("ops").size() >= 1);
        assertTrue(job1.get("intervalSec").asInt() > 0);
        assertTrue(job1.get("timeoutMs").asInt() > 0);
        assertTrue(SLOTS.contains(job1.get("slot").asText()));

        // 请求体 collectorId 与认证头不一致 → 400
        assertError(exchange(HttpMethod.POST, "/internal/v1/heartbeat", null, obj("collectorId", "c-other"),
                Map.of("X-Collector-Id", collectorId, "X-Collector-Token", collectorToken)), 400, "NOP-1001");

        // 采集器列表（管理员）
        ResponseEntity<JsonNode> list = get("/api/v1/collectors?siteId=" + siteA, t);
        assertOk(list);
        assertEquals(1, data(list).get("total").asInt());
        JsonNode c = data(list).get("items").get(0);
        assertEquals(collectorId, c.get("id").asText());
        assertEquals(siteA, c.get("siteId").asText());
        assertEquals("edge-sh-01", c.get("name").asText());
        assertEquals("collector", c.get("role").asText());
        assertEquals("online", c.get("status").asText());
        assertEquals("0.1.0", c.get("version").asText());
        assertFalse(c.get("lastHeartbeatAt").isNull());
        assertTrue(c.get("capabilities").asText().contains("snmp"));
        assertFalse(list.getBody().toString().contains(collectorToken));
        assertError(get("/api/v1/collectors?status=weird", t), 400, "NOP-1001");
        ResponseEntity<JsonNode> online = get("/api/v1/collectors?status=online", t);
        assertOk(online);
        assertEquals(1, data(online).get("total").asInt());

        // 站点状态反映采集器在线
        ResponseEntity<JsonNode> ss = get("/api/v1/sites/" + siteA + "/status", t);
        assertOk(ss);
        assertEquals(1, data(ss).get("collectors").get("total").asInt());
        assertEquals(1, data(ss).get("collectors").get("online").asInt());
        assertEquals("online", data(ss).get("collectors").get("status").asText());
    }

    // ------------------------------------------------------------------
    // 11 结果入库、端口、指标聚合与 sync
    // ------------------------------------------------------------------

    private ObjectNode val(String oid, String index, String type, Object value) {
        return obj("oid", oid, "index", index, "type", type, "value", value);
    }

    private ObjectNode result(String deviceId, long collectedAt, List<ObjectNode> values) {
        ArrayNode arr = mapper.createArrayNode();
        values.forEach(arr::add);
        return obj("protocol", "result/v0", "jobId", "j-" + deviceId, "siteId", siteA, "deviceId", deviceId,
                "collectedAt", collectedAt, "values", arr, "truncated", false, "error", null);
    }

    private ResponseEntity<JsonNode> sendResults(String collectorIdHeader, String collectorTokenHeader, ObjectNode... results) {
        ArrayNode arr = mapper.createArrayNode();
        for (ObjectNode r : results) {
            arr.add(r);
        }
        return exchange(HttpMethod.POST, "/internal/v1/results", null, obj("results", arr),
                Map.of("X-Collector-Id", collectorIdHeader, "X-Collector-Token", collectorTokenHeader));
    }

    @Test
    @Order(11)
    void resultIngestionPortsMetricsAndSync() {
        String t = admin();
        // 结果接口校验
        assertError(exchange(HttpMethod.POST, "/internal/v1/results", null, obj(),
                Map.of("X-Collector-Id", collectorId, "X-Collector-Token", collectorToken)), 400, "NOP-1001");
        assertError(post("/internal/v1/results", null, obj("results", arr())), 401, "NOP-2001");
        assertError(exchange(HttpMethod.POST, "/internal/v1/sync", null, null,
                Map.of("X-Collector-Id", collectorId, "X-Collector-Token", collectorToken)), 400, "NOP-1001");

        long t1 = nextCollectedAt();
        List<ObjectNode> values1 = new ArrayList<>();
        values1.add(val("1.3.6.1.2.1.1.3.0", null, "timeticks", 12345));
        values1.add(val("1.3.6.1.2.1.2.2.1.2.1", "1", "string", "Gi0/1"));
        values1.add(val("1.3.6.1.2.1.2.2.1.7.1", "1", "integer", 1));
        values1.add(val("1.3.6.1.2.1.2.2.1.8.1", "1", "integer", 1));
        values1.add(val("1.3.6.1.2.1.31.1.1.1.15.1", "1", "gauge", 1000));
        ObjectNode r1 = result(deviceA1, t1, values1);

        // 首次上报：accepted
        ResponseEntity<JsonNode> first = sendResults(collectorId, collectorToken, r1);
        assertOk(first);
        JsonNode fd = data(first);
        assertEquals(1, fd.get("accepted").asInt());
        assertEquals(0, fd.get("duplicate").asInt());
        assertEquals(0, fd.get("rejected").asInt());
        assertEquals("accepted", fd.get("results").get(0).get("status").asText());
        assertEquals("j-" + deviceA1, fd.get("results").get(0).get("jobId").asText());

        // 重复上报：duplicate（幂等）
        ResponseEntity<JsonNode> dup = sendResults(collectorId, collectorToken, r1);
        assertOk(dup);
        assertEquals(1, data(dup).get("duplicate").asInt());
        assertEquals(0, data(dup).get("accepted").asInt());
        assertEquals("duplicate", data(dup).get("results").get(0).get("status").asText());

        // 设备上线
        ResponseEntity<JsonNode> dev = get("/api/v1/devices/" + deviceA1, t);
        assertOk(dev);
        assertEquals("online", data(dev).get("lastStatus").asText());
        assertFalse(data(dev).get("lastSeenAt").isNull());

        // 端口列表
        ResponseEntity<JsonNode> ports = get("/api/v1/devices/" + deviceA1 + "/ports", t);
        assertOk(ports);
        JsonNode pd = data(ports);
        assertEquals(deviceA1, pd.get("deviceId").asText());
        assertTrue(pd.get("directlyCollected").asBoolean());
        assertEquals(1, pd.get("items").size());
        JsonNode port = pd.get("items").get(0);
        assertEquals(1, port.get("ifIndex").asInt());
        assertEquals("Gi0/1", port.get("ifName").asText());
        assertEquals("up", port.get("adminStatus").asText());
        assertEquals("up", port.get("operStatus").asText());
        assertEquals(1000, port.get("speedMbps").asInt());

        // 指标原始点
        ResponseEntity<JsonNode> m1 = get("/api/v1/devices/" + deviceA1 + "/metrics?metric=sys_uptime&from=" + (t1 - 1000)
                + "&to=" + (t1 + 1000), t);
        assertOk(m1);
        JsonNode md1 = data(m1);
        assertEquals("sys_uptime", md1.get("metric").asText());
        assertEquals(1, md1.get("points").size());
        assertEquals(t1, md1.get("points").get(0).get("at").asLong());
        assertEquals(12345.0, md1.get("points").get(0).get("value").asDouble());

        // 再上报一个点，按 step 聚合求平均
        long t2 = t1 + 60_000L;
        ObjectNode r2 = result(deviceA1, t2, List.of(val("1.3.6.1.2.1.1.3.0", null, "timeticks", 12405)));
        ResponseEntity<JsonNode> second = sendResults(collectorId, collectorToken, r2);
        assertOk(second);
        assertEquals(1, data(second).get("accepted").asInt());
        ResponseEntity<JsonNode> m2 = get("/api/v1/devices/" + deviceA1 + "/metrics?metric=sys_uptime&from=" + t1
                + "&to=" + (t1 + 120_001) + "&step=120", t);
        assertOk(m2);
        JsonNode md2 = data(m2);
        assertEquals(120, md2.get("step").asInt());
        assertEquals(1, md2.get("points").size());
        assertEquals(t1, md2.get("points").get(0).get("at").asLong());
        assertEquals(12375.0, md2.get("points").get(0).get("value").asDouble());

        // 指标接口校验
        assertError(get("/api/v1/devices/" + deviceA1 + "/metrics", t), 400, "NOP-1001");
        assertError(get("/api/v1/devices/" + deviceA1 + "/metrics?metric=bad%20name", t), 400, "NOP-1001");
        assertError(get("/api/v1/devices/" + deviceA1 + "/metrics?metric=sys_uptime&from=" + t2 + "&to=" + t1, t), 400, "NOP-1001");
        assertError(get("/api/v1/devices/" + deviceA1 + "/metrics?metric=sys_uptime&from=" + (t2 - 32L * 86_400_000L)
                + "&to=" + t2, t), 400, "NOP-1001");
        // 6000 秒窗口按 1 秒聚合 → 6000 个桶，超过 5000 上限
        assertError(get("/api/v1/devices/" + deviceA1 + "/metrics?metric=sys_uptime&from=" + (t2 - 6_000_000)
                + "&to=" + t2 + "&step=1", t), 400, "NOP-1001");
        assertError(get("/api/v1/devices/" + deviceA1 + "/metrics?metric=sys_uptime&step=0", t), 400, "NOP-1001");
        assertError(get("/api/v1/devices/d-nope/metrics?metric=sys_uptime", t), 404, "NOP-3001");
        assertError(get("/api/v1/devices/d-nope/ports", t), 404, "NOP-3001");

        // 被拒绝的结果：设备不属于本站点 / 协议不支持 / 未知设备
        ObjectNode wrongSite = result(deviceB1, nextCollectedAt(), List.of(val("1.3.6.1.2.1.1.3.0", null, "timeticks", 1)));
        wrongSite.put("siteId", siteB);
        ObjectNode badProtocol = result(deviceA1, nextCollectedAt(), List.of());
        badProtocol.put("protocol", "result/v9");
        ObjectNode unknownDevice = result("d-nope", nextCollectedAt(), List.of());
        ResponseEntity<JsonNode> rejected = sendResults(collectorId, collectorToken, wrongSite, badProtocol, unknownDevice);
        assertOk(rejected);
        assertEquals(0, data(rejected).get("accepted").asInt());
        assertEquals(3, data(rejected).get("rejected").asInt());
        assertEquals("rejected", data(rejected).get("results").get(0).get("status").asText());
        assertEquals("rejected", data(rejected).get("results").get(1).get("status").asText());
        assertEquals("rejected", data(rejected).get("results").get(2).get("status").asText());

        // 错误结果（采集失败）：accepted 但不更新在线状态
        long beforeSeen = jdbc.queryForObject("SELECT last_seen_at FROM device WHERE id = ?", Long.class, deviceA1);
        ObjectNode errResult = obj("protocol", "result/v0", "jobId", "j-" + deviceA1, "siteId", siteA, "deviceId", deviceA1,
                "collectedAt", nextCollectedAt(), "values", arr(), "truncated", false,
                "error", obj("code", "TIMEOUT", "message", "请求超时"));
        ResponseEntity<JsonNode> err = sendResults(collectorId, collectorToken, errResult);
        assertOk(err);
        assertEquals(1, data(err).get("accepted").asInt());
        assertTrue(data(err).get("results").get(0).get("message").asText().contains("TIMEOUT"));
        assertEquals(beforeSeen, jdbc.queryForObject("SELECT last_seen_at FROM device WHERE id = ?", Long.class, deviceA1));

        // sync：心跳 + 结果一次完成
        long t3 = nextCollectedAt();
        ObjectNode r3 = result(deviceA1, t3, List.of(val("1.3.6.1.2.1.1.3.0", null, "timeticks", 12500)));
        ResponseEntity<JsonNode> sync = exchange(HttpMethod.POST, "/internal/v1/sync", null,
                obj("heartbeat", obj("version", "0.1.0", "queue", obj("count", 2, "bytes", 128)),
                        "results", arr(r3)),
                Map.of("X-Collector-Id", collectorId, "X-Collector-Token", collectorToken));
        assertOk(sync);
        JsonNode sd = data(sync);
        assertTrue(sd.get("ok").asBoolean());
        assertEquals(hdJobCount(sd), sd.get("heartbeat").get("pendingJobs").asInt());
        assertTrue(SLOTS.contains(sd.get("heartbeat").get("policy").get("slot").asText()));
        assertEquals(1, sd.get("results").get("accepted").asInt());

        // 同步后采集器队列积压已更新
        ResponseEntity<JsonNode> list = get("/api/v1/collectors?siteId=" + siteA, t);
        assertOk(list);
        assertEquals(2, data(list).get("items").get(0).get("queueCount").asInt());
        assertEquals(128, data(list).get("items").get(0).get("queueBytes").asLong());
    }

    private static int hdJobCount(JsonNode syncData) {
        return syncData.get("heartbeat").get("jobs").size();
    }

    // ------------------------------------------------------------------
    // 12 用户与角色、离线告警状态机
    // ------------------------------------------------------------------

    private String insertUser(String username, String roleCode, String status, String... siteIds) {
        String id = "u-" + username;
        jdbc.update("INSERT INTO sys_user (id, username, password_hash, display_name, role_code, status, created_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?)", id, username, encoder.encode(USER_PASSWORD), username, roleCode, status, 0L);
        for (String siteId : siteIds) {
            jdbc.update("INSERT INTO sys_user_site (user_id, site_id) VALUES (?, ?)", id, siteId);
        }
        return id;
    }

    @Test
    @Order(12)
    void rolesAndOfflineAlarmLifecycle() {
        String t = admin();
        viewerUserId = insertUser("viewer1", "viewer", "active", siteA);
        operatorUserId = insertUser("operator1", "operator", "active", siteA);
        designerUserId = insertUser("designer1", "designer", "active", siteA);
        insertUser("disabled1", "viewer", "disabled", siteA);

        // 停用账号无法登录
        assertError(login("disabled1", USER_PASSWORD), 403, "NOP-2101");
        // 空密码 400
        assertError(login("viewer1", ""), 400, "NOP-1001");

        viewerToken = loginToken("viewer1", USER_PASSWORD);
        operatorToken = loginToken("operator1", USER_PASSWORD);
        designerToken = loginToken("designer1", USER_PASSWORD);

        ResponseEntity<JsonNode> me = get("/api/v1/auth/me", viewerToken);
        assertOk(me);
        JsonNode v = data(me);
        assertEquals(viewerUserId, v.get("id").asText());
        assertEquals("viewer", v.get("roleCode").asText());
        assertFalse(v.get("allSites").asBoolean());
        assertEquals(1, v.get("siteIds").size());
        assertEquals(siteA, v.get("siteIds").get(0).asText());
        assertEquals(3, v.get("permissions").size());

        // ---- 离线告警 ----
        long now = System.currentTimeMillis();
        jdbc.update("UPDATE device SET last_seen_at = ? WHERE id = ?", now - 200_000L, deviceA1);
        int offline = monitor.detectOffline(now);
        assertTrue(offline >= 1, "应至少判定设备 A1 离线");
        // 再次扫描不重复告警
        assertEquals(0, monitor.detectOffline(now));

        ResponseEntity<JsonNode> alarms = get("/api/v1/alarms?deviceId=" + deviceA1 + "&state=active", t);
        assertOk(alarms);
        assertEquals(1, data(alarms).get("total").asInt());
        JsonNode alarm = data(alarms).get("items").get(0);
        String alarmId = alarm.get("id").asText();
        assertTrue(alarmId.startsWith("a-"));
        assertEquals(siteA, alarm.get("siteId").asText());
        assertEquals(deviceA1, alarm.get("deviceId").asText());
        assertEquals("device_offline", alarm.get("type").asText());
        assertEquals("P2", alarm.get("level").asText());
        assertEquals("active", alarm.get("state").asText());
        assertTrue(alarm.get("title").asText().contains("核心交换机-01改"));
        assertEquals(1, alarm.get("count").asInt());

        // 过滤与校验
        assertError(get("/api/v1/alarms?level=P9", t), 400, "NOP-1001");
        assertError(get("/api/v1/alarms?state=bogus", t), 400, "NOP-1001");
        ResponseEntity<JsonNode> siteBAlarms = get("/api/v1/alarms?siteId=" + siteB, t);
        assertOk(siteBAlarms);
        assertEquals(0, data(siteBAlarms).get("total").asInt());
        ResponseEntity<JsonNode> p2 = get("/api/v1/alarms?level=p2&type=device_offline", t);
        assertOk(p2);
        assertEquals(1, data(p2).get("total").asInt());

        // 权限：viewer 不能确认/清除；operator 可以
        assertError(post("/api/v1/alarms/" + alarmId + "/ack", viewerToken, obj("note", "x")), 403, "NOP-2101");
        assertError(post("/api/v1/alarms/" + alarmId + "/clear", viewerToken, null), 403, "NOP-2101");
        assertError(post("/api/v1/alarms/a-nope/ack", operatorToken, null), 404, "NOP-3001");

        ResponseEntity<JsonNode> acked = post("/api/v1/alarms/" + alarmId + "/ack", operatorToken, obj("note", "已确认，正在排查"));
        assertOk(acked);
        assertEquals("acked", data(acked).get("state").asText());
        assertEquals(operatorUserId, data(acked).get("ackedBy").asText());
        assertEquals("已确认，正在排查", data(acked).get("ackedNote").asText());
        assertFalse(data(acked).get("ackedAt").isNull());
        // 重复确认幂等
        ResponseEntity<JsonNode> ackedAgain = post("/api/v1/alarms/" + alarmId + "/ack", operatorToken, null);
        assertOk(ackedAgain);
        assertEquals("acked", data(ackedAgain).get("state").asText());

        // 设备重新上报 → 上线并恢复告警
        ObjectNode recover = result(deviceA1, nextCollectedAt(), List.of(val("1.3.6.1.2.1.1.3.0", null, "timeticks", 13000)));
        ResponseEntity<JsonNode> rec = sendResults(collectorId, collectorToken, recover);
        assertOk(rec);
        assertEquals(1, data(rec).get("accepted").asInt());
        assertEquals("online", data(get("/api/v1/devices/" + deviceA1, t)).get("lastStatus").asText());
        Map<String, Object> alarmRow = jdbc.queryForMap("SELECT state, recovered_at FROM alarm_event WHERE id = ?", alarmId);
        assertEquals("recovered", alarmRow.get("state"));
        assertNotNull(alarmRow.get("recovered_at"));
        // 上下线事件成对：先 down 后 up，up 带持续时长
        List<Map<String, Object>> offlineEvents = jdbc.queryForList(
                "SELECT status, duration_ms FROM offline_event WHERE device_id = ? ORDER BY at, id", deviceA1);
        assertTrue(offlineEvents.size() >= 2);
        assertEquals("down", offlineEvents.get(offlineEvents.size() - 2).get("status"));
        assertEquals("up", offlineEvents.get(offlineEvents.size() - 1).get("status"));
        assertNotNull(offlineEvents.get(offlineEvents.size() - 1).get("duration_ms"));

        // 已恢复告警不能再确认 → 409；可清除
        assertError(post("/api/v1/alarms/" + alarmId + "/ack", operatorToken, null), 409, "NOP-3101");
        ResponseEntity<JsonNode> cleared = post("/api/v1/alarms/" + alarmId + "/clear", operatorToken, null);
        assertOk(cleared);
        assertEquals("cleared", data(cleared).get("state").asText());
        assertFalse(data(cleared).get("clearedAt").isNull());
        // 清除幂等
        ResponseEntity<JsonNode> clearedAgain = post("/api/v1/alarms/" + alarmId + "/clear", operatorToken, null);
        assertOk(clearedAgain);
        assertEquals("cleared", data(clearedAgain).get("state").asText());

        ResponseEntity<JsonNode> clearedList = get("/api/v1/alarms?state=cleared&deviceId=" + deviceA1, t);
        assertOk(clearedList);
        assertEquals(1, data(clearedList).get("total").asInt());
        assertEquals(alarmId, data(clearedList).get("items").get(0).get("id").asText());
    }

    // ------------------------------------------------------------------
    // 13 RBAC 与站点数据范围
    // ------------------------------------------------------------------

    @Test
    @Order(13)
    void rbacAndSiteScope() {
        // viewer：只读，且只能看站点 A
        ResponseEntity<JsonNode> sites = get("/api/v1/sites", viewerToken);
        assertOk(sites);
        assertEquals(1, data(sites).get("total").asInt());
        assertEquals(siteA, data(sites).get("items").get(0).get("id").asText());
        assertOk(get("/api/v1/sites/" + siteA, viewerToken));
        assertError(get("/api/v1/sites/" + siteB, viewerToken), 403, "NOP-2103");
        assertError(get("/api/v1/sites/" + siteB + "/status", viewerToken), 403, "NOP-2103");

        ResponseEntity<JsonNode> devices = get("/api/v1/devices", viewerToken);
        assertOk(devices);
        assertEquals(4, data(devices).get("total").asInt());
        for (JsonNode item : data(devices).get("items")) {
            assertEquals(siteA, item.get("siteId").asText());
        }
        assertError(get("/api/v1/devices?siteId=" + siteB, viewerToken), 403, "NOP-2103");
        assertError(get("/api/v1/devices/" + deviceB1, viewerToken), 403, "NOP-2103");
        assertError(get("/api/v1/devices/" + deviceB1 + "/ports", viewerToken), 403, "NOP-2103");
        assertOk(get("/api/v1/devices/" + deviceA1 + "/ports", viewerToken));
        assertOk(get("/api/v1/topology?siteId=" + siteA, viewerToken));
        assertError(get("/api/v1/topology?siteId=" + siteB, viewerToken), 403, "NOP-2103");
        assertError(get("/api/v1/ha-groups?siteId=" + siteB, viewerToken), 403, "NOP-2103");

        ResponseEntity<JsonNode> collectors = get("/api/v1/collectors", viewerToken);
        assertOk(collectors);
        assertEquals(1, data(collectors).get("total").asInt());
        assertEquals(siteA, data(collectors).get("items").get(0).get("siteId").asText());
        assertError(get("/api/v1/collectors?siteId=" + siteB, viewerToken), 403, "NOP-2103");

        ResponseEntity<JsonNode> alarms = get("/api/v1/alarms", viewerToken);
        assertOk(alarms);
        assertTrue(data(alarms).get("total").asInt() >= 1);
        for (JsonNode item : data(alarms).get("items")) {
            assertEquals(siteA, item.get("siteId").asText());
        }
        assertError(get("/api/v1/alarms?siteId=" + siteB, viewerToken), 403, "NOP-2103");

        // viewer 无任何写权限
        assertError(post("/api/v1/devices", viewerToken, obj("siteId", siteA, "name", "x", "mgmtIp", "10.10.0.90")), 403, "NOP-2101");
        assertError(put("/api/v1/devices/" + deviceA1, viewerToken, obj("name", "x")), 403, "NOP-2101");
        assertError(delete("/api/v1/devices/" + deviceA1, viewerToken), 403, "NOP-2101");
        assertError(post("/api/v1/sites", viewerToken, obj("code", "NO-PERM", "name", "x")), 403, "NOP-2101");
        assertError(post("/api/v1/topology/links", viewerToken, obj("siteId", siteA, "srcDeviceId", deviceA1, "dstDeviceId", deviceA2)),
                403, "NOP-2101");
        assertError(put("/api/v1/topology/nodes/" + deviceA1, viewerToken, obj("x", 1, "y", 2)), 403, "NOP-2101");
        assertError(post("/api/v1/ha-groups", viewerToken, obj("siteId", siteA, "name", "x")), 403, "NOP-2101");
        assertError(post("/api/v1/tools/ping", viewerToken, obj("target", "127.0.0.1", "count", 1)), 403, "NOP-2101");
        assertError(post("/api/v1/tools/port-check", viewerToken, obj("target", "127.0.0.1", "port", 80)), 403, "NOP-2101");
        assertError(get("/api/v1/tokens", viewerToken), 403, "NOP-2101");
        assertError(post("/api/v1/tokens", viewerToken, obj("name", "x")), 403, "NOP-2101");
        assertError(get("/api/v1/records/audit", viewerToken), 403, "NOP-2101");
        assertError(post("/api/v1/sites/" + siteA + "/collector-token", viewerToken, null), 403, "NOP-2101");

        // designer：可建设备与拓扑，不能处理告警 / 管理令牌 / 看审计；仅站点 A
        ResponseEntity<JsonNode> created = post("/api/v1/devices", designerToken, obj("siteId", siteA, "name", "设计人员建的设备",
                "mgmtIp", "10.10.0.250"));
        assertOk(created);
        String designerDeviceId = data(created).get("id").asText();
        assertOk(put("/api/v1/devices/" + designerDeviceId, designerToken, obj("name", "设计人员改的设备")));
        assertOk(delete("/api/v1/devices/" + designerDeviceId, designerToken));
        assertError(post("/api/v1/devices", designerToken, obj("siteId", siteB, "name", "x", "mgmtIp", "10.20.0.250")),
                403, "NOP-2103");
        assertError(put("/api/v1/topology/nodes/" + deviceB1, designerToken, obj("x", 1, "y", 2)), 403, "NOP-2103");
        // 告警恢复前在 12 已清除，这里验证权限（即使告警不存在也先判权限）
        assertError(post("/api/v1/alarms/a-any/ack", designerToken, null), 403, "NOP-2101");
        assertError(post("/api/v1/alarms/a-any/clear", designerToken, null), 403, "NOP-2101");
        assertError(get("/api/v1/tokens", designerToken), 403, "NOP-2101");
        assertError(get("/api/v1/records/audit", designerToken), 403, "NOP-2101");
        assertError(post("/api/v1/sites", designerToken, obj("code", "NO-PERM", "name", "x")), 403, "NOP-2101");

        // operator：可确认告警、使用工具，不能建设备 / 管令牌 / 看审计；仅站点 A
        assertError(post("/api/v1/devices", operatorToken, obj("siteId", siteA, "name", "x", "mgmtIp", "10.10.0.91")),
                403, "NOP-2101");
        assertError(post("/api/v1/devices", operatorToken, obj("siteId", siteB, "name", "x", "mgmtIp", "10.20.0.91")),
                403, "NOP-2101");
        assertError(get("/api/v1/devices/" + deviceB1, operatorToken), 403, "NOP-2103");
        assertError(get("/api/v1/tokens", operatorToken), 403, "NOP-2101");
        assertError(get("/api/v1/records/audit", operatorToken), 403, "NOP-2101");
        assertOk(get("/api/v1/devices", operatorToken));
        for (JsonNode item : data(get("/api/v1/devices", operatorToken)).get("items")) {
            assertEquals(siteA, item.get("siteId").asText());
        }
    }

    // ------------------------------------------------------------------
    // 14 审计记录
    // ------------------------------------------------------------------

    @Test
    @Order(14)
    void auditRecordsAreQueryable() {
        String t = admin();
        ResponseEntity<JsonNode> r = get("/api/v1/records/audit?action=device.create&limit=5", t);
        assertOk(r);
        JsonNode d = data(r);
        assertTrue(d.get("items").size() >= 1 && d.get("items").size() <= 5);
        for (JsonNode item : d.get("items")) {
            assertEquals("device.create", item.get("action").asText());
            assertEquals("device", item.get("objectType").asText());
            assertFalse(item.get("objectId").asText().isBlank());
            assertFalse(item.get("after").asText().isBlank());
            assertFalse(item.get("traceId").asText().isBlank());
            assertTrue(item.get("id").asLong() > 0);
            assertTrue(item.get("at").asLong() > 0);
        }
        // 按对象检索
        ResponseEntity<JsonNode> byObj = get("/api/v1/records/audit?objectType=site&objectId=" + siteA, t);
        assertOk(byObj);
        assertTrue(data(byObj).get("items").size() >= 2); // site.create + site.update
        // 按站点检索
        ResponseEntity<JsonNode> bySite = get("/api/v1/records/audit?siteId=" + siteA + "&action=site.update", t);
        assertOk(bySite);
        assertEquals(1, data(bySite).get("items").size());
        // 分页参数
        ResponseEntity<JsonNode> paged = get("/api/v1/records/audit?limit=2&offset=1", t);
        assertOk(paged);
        assertEquals(2, data(paged).get("limit").asInt());
        assertEquals(1, data(paged).get("offset").asInt());
        assertEquals(2, data(paged).get("items").size());
        // 不支持的记录类型
        assertError(get("/api/v1/records/syslog", t), 400, "NOP-1001");
        // 审计日志只追加：确认告警处理已留痕
        Integer acks = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action = 'alarm.ack' AND user_id = ?",
                Integer.class, operatorUserId);
        assertTrue(acks != null && acks >= 1);
        // 凭据明文未进入审计（credentialRef 仅为引用）
        List<String> auditTexts = jdbc.queryForList("SELECT COALESCE(\"before\", '') || ' ' || COALESCE(\"after\", '') FROM audit_log", String.class);
        for (String text : auditTexts) {
            assertFalse(text.contains(USER_PASSWORD));
            assertFalse(text.contains("public-community-plaintext"));
        }
    }

    // ------------------------------------------------------------------
    // 15 工具：ping 与端口探测
    // ------------------------------------------------------------------

    @Test
    @Order(15)
    void toolsPingAndPortCheck() throws Exception {
        // ping 本机
        ResponseEntity<JsonNode> ping = post("/api/v1/tools/ping", operatorToken,
                obj("target", "127.0.0.1", "count", 2, "timeoutMs", 1000));
        assertOk(ping);
        JsonNode pd = data(ping);
        assertEquals("127.0.0.1", pd.get("target").asText());
        assertEquals("127.0.0.1", pd.get("resolvedIp").asText());
        assertEquals(2, pd.get("sent").asInt());
        assertTrue(pd.get("received").asInt() >= 0 && pd.get("received").asInt() <= 2);
        assertEquals("center", pd.get("executor").asText());
        assertTrue(pd.get("lossPercent").asDouble() >= 0.0 && pd.get("lossPercent").asDouble() <= 100.0);
        assertTrue(pd.get("reachable").isBoolean());
        assertTrue(pd.get("durationMs").asLong() >= 0);

        // ping 参数校验
        assertError(post("/api/v1/tools/ping", operatorToken, obj("target", "bad host!", "count", 1)), 400, "NOP-1001");
        assertError(post("/api/v1/tools/ping", operatorToken, obj("target", "127.0.0.1", "count", 0)), 400, "NOP-1001");
        assertError(post("/api/v1/tools/ping", operatorToken, obj("target", "127.0.0.1", "count", 11)), 400, "NOP-1001");
        assertError(post("/api/v1/tools/ping", operatorToken, obj("target", "127.0.0.1", "timeoutMs", 50)), 400, "NOP-1001");
        assertError(post("/api/v1/tools/ping", operatorToken, obj("target", "127.0.0.1", "executor", "edge")), 400, "NOP-1001");
        assertError(post("/api/v1/tools/ping", operatorToken, obj("count", 1)), 400, "NOP-1001");

        // port-check：本机临时监听端口应为 open
        int openPort;
        try (ServerSocket server = new ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"))) {
            openPort = server.getLocalPort();
            ResponseEntity<JsonNode> open = post("/api/v1/tools/port-check", operatorToken,
                    obj("target", "127.0.0.1", "port", openPort, "timeoutMs", 2000));
            assertOk(open);
            JsonNode od = data(open);
            assertEquals(openPort, od.get("port").asInt());
            assertTrue(od.get("open").asBoolean());
            assertFalse(od.get("latencyMs").isNull());
            assertTrue(od.get("error").isNull());
            assertEquals("center", od.get("executor").asText());
        }
        // 关闭后应为 closed（连接被拒绝或超时）
        ResponseEntity<JsonNode> closed = post("/api/v1/tools/port-check", operatorToken,
                obj("target", "127.0.0.1", "port", openPort, "timeoutMs", 3000));
        assertOk(closed);
        assertFalse(data(closed).get("open").asBoolean());
        assertFalse(data(closed).get("error").isNull());

        // port-check 参数校验
        assertError(post("/api/v1/tools/port-check", operatorToken, obj("target", "127.0.0.1")), 400, "NOP-1001");
        assertError(post("/api/v1/tools/port-check", operatorToken, obj("target", "127.0.0.1", "port", 0)), 400, "NOP-1001");
        assertError(post("/api/v1/tools/port-check", operatorToken, obj("target", "127.0.0.1", "port", 70000)), 400, "NOP-1001");
        assertError(post("/api/v1/tools/port-check", operatorToken, obj("target", "127.0.0.1", "port", 80, "executor", "edge")),
                400, "NOP-1001");

        // 设计人员同样具备 tools:use
        assertOk(post("/api/v1/tools/port-check", designerToken, obj("target", "127.0.0.1", "port", openPort, "timeoutMs", 3000)));
    }

    // ------------------------------------------------------------------
    // 16 WebSocket 事件推送
    // ------------------------------------------------------------------

    private static final class CollectingListener implements WebSocket.Listener {
        final BlockingQueue<String> messages = new LinkedBlockingQueue<>();
        final StringBuilder buffer = new StringBuilder();
        volatile Throwable error;

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            buffer.append(data);
            if (last) {
                messages.add(buffer.toString());
                buffer.setLength(0);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            this.error = error;
        }
    }

    private URI wsUri(String token) {
        String base = rest.getRootUri();
        String wsBase = base.startsWith("https://") ? "wss://" + base.substring(8) : "ws://" + base.substring(7);
        return URI.create(wsBase + "/ws" + (token == null ? "" : "?token=" + URLEncoder.encode(token, StandardCharsets.UTF_8)));
    }

    private JsonNode awaitTopic(CollectingListener listener, String topic, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (true) {
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 0) {
                return null;
            }
            String msg = listener.messages.poll(remain, TimeUnit.MILLISECONDS);
            if (msg == null) {
                return null;
            }
            JsonNode node = mapper.readTree(msg);
            if (topic.equals(node.get("topic").asText())) {
                return node;
            }
        }
    }

    private static void closeQuietly(WebSocket ws) {
        try {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(2, TimeUnit.SECONDS);
        } catch (Exception e) {
            ws.abort();
        }
    }

    /** 客户端 buildAsync 完成时服务端可能尚未执行 afterConnectionEstablished，等待服务端登记连接后再触发事件。 */
    private void awaitWsConnections(int expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (wsHandler.connectionCount() < expected && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertEquals(expected, wsHandler.connectionCount(), "WebSocket 连接未在预期时间内建立");
    }

    @Test
    @Order(16)
    void webSocketPushesFilteredEvents() throws Exception {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

        // 无令牌 / 坏令牌握手被拒绝（401）
        ExecutionException noToken = assertThrows(ExecutionException.class,
                () -> client.newWebSocketBuilder().buildAsync(wsUri(null), new CollectingListener()).get(5, TimeUnit.SECONDS));
        assertTrue(noToken.getCause() instanceof WebSocketHandshakeException, String.valueOf(noToken.getCause()));
        ExecutionException badToken = assertThrows(ExecutionException.class,
                () -> client.newWebSocketBuilder().buildAsync(wsUri("not.a.jwt"), new CollectingListener()).get(5, TimeUnit.SECONDS));
        assertTrue(badToken.getCause() instanceof WebSocketHandshakeException, String.valueOf(badToken.getCause()));

        // 管理员连接
        CollectingListener adminListener = new CollectingListener();
        WebSocket adminWs = client.newWebSocketBuilder().buildAsync(wsUri(admin()), adminListener).get(5, TimeUnit.SECONDS);
        awaitWsConnections(1);
        WebSocket viewerWs = null;
        try {
            // 1) 拓扑节点变化 → topology.changed
            assertOk(put("/api/v1/topology/nodes/" + deviceA1, admin(), obj("x", 200, "y", 150, "layer", 2)));
            JsonNode topoEvent = awaitTopic(adminListener, "topology.changed", 5000);
            assertNotNull(topoEvent, "应收到 topology.changed 事件");
            assertEquals(siteA, topoEvent.get("siteId").asText());
            assertTrue(topoEvent.get("at").asLong() > 0);
            assertEquals("node.updated", topoEvent.get("payload").get("changeType").asText());
            assertEquals(deviceA1, topoEvent.get("payload").get("deviceId").asText());

            // 2) 设备离线 → device.status(offline) + alarm.raised
            long now = System.currentTimeMillis();
            jdbc.update("UPDATE device SET last_seen_at = ? WHERE id = ?", now - 200_000L, deviceA1);
            assertTrue(monitor.detectOffline(now) >= 1);
            JsonNode offlineEvent = awaitTopic(adminListener, "device.status", 5000);
            assertNotNull(offlineEvent, "应收到 device.status 事件");
            assertEquals(siteA, offlineEvent.get("siteId").asText());
            assertEquals(deviceA1, offlineEvent.get("payload").get("deviceId").asText());
            assertEquals("offline", offlineEvent.get("payload").get("status").asText());
            JsonNode raised = awaitTopic(adminListener, "alarm.raised", 5000);
            assertNotNull(raised, "应收到 alarm.raised 事件");
            assertEquals(siteA, raised.get("siteId").asText());
            assertEquals("device_offline", raised.get("payload").get("type").asText());
            assertEquals("P2", raised.get("payload").get("level").asText());
            String alarmId = raised.get("payload").get("alarmId").asText();
            assertTrue(alarmId.startsWith("a-"));

            // 3) 设备重新上报 → device.status(online) + alarm.recovered
            ObjectNode recover = result(deviceA1, nextCollectedAt(), List.of(val("1.3.6.1.2.1.1.3.0", null, "timeticks", 14000)));
            assertOk(sendResults(collectorId, collectorToken, recover));
            JsonNode onlineEvent = awaitTopic(adminListener, "device.status", 5000);
            assertNotNull(onlineEvent, "应收到上线 device.status 事件");
            assertEquals("online", onlineEvent.get("payload").get("status").asText());
            JsonNode recovered = awaitTopic(adminListener, "alarm.recovered", 5000);
            assertNotNull(recovered, "应收到 alarm.recovered 事件");
            assertEquals(alarmId, recovered.get("payload").get("alarmId").asText());

            // 4) 站点范围过滤：viewer1 只订阅站点 A，不应收到站点 B 的拓扑事件
            CollectingListener viewerListener = new CollectingListener();
            viewerWs = client.newWebSocketBuilder().buildAsync(wsUri(viewerToken), viewerListener).get(5, TimeUnit.SECONDS);
            awaitWsConnections(2);
            assertOk(put("/api/v1/topology/nodes/" + deviceB1, admin(), obj("x", 10, "y", 10)));
            JsonNode siteBEvent = awaitTopic(adminListener, "topology.changed", 5000);
            assertNotNull(siteBEvent, "管理员应收到站点 B 的 topology.changed 事件");
            assertEquals(siteB, siteBEvent.get("siteId").asText());
            String leaked = viewerListener.messages.poll(800, TimeUnit.MILLISECONDS);
            assertNull(leaked, "viewer1 不应收到站点 B 的事件：" + leaked);

            // 清理：清除测试中产生的离线告警
            assertOk(post("/api/v1/alarms/" + alarmId + "/clear", admin(), null));
        } finally {
            closeQuietly(adminWs);
            if (viewerWs != null) {
                closeQuietly(viewerWs);
            }
        }
        // 断开后连接数归零（等待服务端回调完成）
        long deadline = System.currentTimeMillis() + 3000;
        while (wsHandler.connectionCount() > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertEquals(0, wsHandler.connectionCount());
    }

    // ------------------------------------------------------------------
    // 17 站点删除保护与编码复用
    // ------------------------------------------------------------------

    @Test
    @Order(17)
    void siteDeletionGuardsAndCodeReuse() {
        String t = admin();
        // 站点下仍有设备 → 409
        assertError(delete("/api/v1/sites/" + siteA, t), 409, "NOP-3101");
        assertError(delete("/api/v1/sites/" + siteB, t), 409, "NOP-3101");

        // 空站点可删除，删除后不可见，编码可复用
        ResponseEntity<JsonNode> c = post("/api/v1/sites", t, obj("code", "TMP-DEL", "name", "临时站点"));
        assertOk(c);
        String siteC = data(c).get("id").asText();
        assertOk(delete("/api/v1/sites/" + siteC, t));
        assertError(get("/api/v1/sites/" + siteC, t), 404, "NOP-3001");
        assertError(delete("/api/v1/sites/" + siteC, t), 404, "NOP-3001");
        // 软删除记录编码已改写为释放形式
        String deletedCode = jdbc.queryForObject("SELECT code FROM site WHERE id = ?", String.class, siteC);
        assertEquals("TMP-DEL#deleted-" + siteC, deletedCode);
        // 用原编码重建成功且为新 ID
        ResponseEntity<JsonNode> again = post("/api/v1/sites", t, obj("code", "TMP-DEL", "name", "临时站点重建"));
        assertOk(again);
        assertNotEquals(siteC, data(again).get("id").asText());
        // 已删除站点不出现在列表中
        ResponseEntity<JsonNode> list = get("/api/v1/sites?keyword=TMP-DEL", t);
        assertOk(list);
        assertEquals(1, data(list).get("total").asInt());
    }

    // ------------------------------------------------------------------
    // 18 边缘端 gzip 压缩请求体（/internal/v1/results、/internal/v1/sync）
    // ------------------------------------------------------------------

    private ResponseEntity<JsonNode> postGzip(String path, Object body, Map<String, String> extraHeaders) {
        byte[] compressed;
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
                gz.write(mapper.writeValueAsBytes(body));
            }
            compressed = out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Content-Encoding", "gzip");
        extraHeaders.forEach(headers::set);
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(compressed, headers), JsonNode.class);
    }

    @Test
    @Order(18)
    void gzipCompressedInternalRequestsAreDecompressed() throws Exception {
        Map<String, String> auth = Map.of("X-Collector-Id", collectorId, "X-Collector-Token", collectorToken);

        // gzip 压缩的 results：正常入库（accepted），重复提交按幂等去重（duplicate）。
        List<ObjectNode> values = new ArrayList<>();
        values.add(val("1.3.6.1.2.1.1.3.0", null, "timeticks", 777));
        values.add(val("1.3.6.1.2.1.2.2.1.8.1", "1", "integer", 1));
        ObjectNode r = result(deviceA1, nextCollectedAt(), values);
        ObjectNode resultsBody = obj("results", arr(r));

        ResponseEntity<JsonNode> first = postGzip("/internal/v1/results", resultsBody, auth);
        assertOk(first);
        assertEquals(1, data(first).get("accepted").asInt());
        assertEquals(0, data(first).get("duplicate").asInt());
        assertEquals(0, data(first).get("rejected").asInt());
        assertEquals("accepted", data(first).get("results").get(0).get("status").asText());

        ResponseEntity<JsonNode> dup = postGzip("/internal/v1/results", resultsBody, auth);
        assertOk(dup);
        assertEquals(0, data(dup).get("accepted").asInt());
        assertEquals(1, data(dup).get("duplicate").asInt());

        // gzip 压缩的 sync：一次完成心跳 + 结果上报。
        ObjectNode hb = obj("collectorId", collectorId, "version", "0.1.0-m0.3", "slot", "STANDARD",
                "queue", obj("count", 0, "bytes", 0));
        ObjectNode syncResult = result(deviceA1, nextCollectedAt(), List.of(val("1.3.6.1.2.1.1.3.0", null, "timeticks", 888)));
        ResponseEntity<JsonNode> sync = postGzip("/internal/v1/sync", obj("heartbeat", hb, "results", arr(syncResult)), auth);
        assertOk(sync);
        JsonNode sd = data(sync);
        assertTrue(sd.get("ok").asBoolean());
        assertEquals("accepted", sd.get("results").get("results").get(0).get("status").asText());
        assertTrue(sd.get("heartbeat").get("ok").asBoolean());
        assertNotNull(sd.get("heartbeat").get("policy").get("slot").asText());
        assertEquals(1, sd.get("results").get("accepted").asInt());

        // 认证仍然生效：gzip 请求缺少采集器令牌 → 401。
        assertError(postGzip("/internal/v1/results", resultsBody, Map.of()), 401, "NOP-2001");

        // 非法 gzip 请求体 → 400 NOP-1001（统一信封 + traceId）。
        HttpHeaders badHeaders = new HttpHeaders();
        badHeaders.setContentType(MediaType.APPLICATION_JSON);
        badHeaders.set("Content-Encoding", "gzip");
        auth.forEach(badHeaders::set);
        ResponseEntity<JsonNode> bad = rest.exchange("/internal/v1/results", HttpMethod.POST,
                new HttpEntity<>("not a gzip stream".getBytes(StandardCharsets.UTF_8), badHeaders), JsonNode.class);
        assertError(bad, 400, "NOP-1001");
        assertEquals("请求体 gzip 解压失败", bad.getBody().get("message").asText());

        // 非 gzip 的普通 JSON 请求不受影响（回归）。
        ObjectNode plainResult = result(deviceA1, nextCollectedAt(), List.of(val("1.3.6.1.2.1.1.3.0", null, "timeticks", 999)));
        ResponseEntity<JsonNode> plain = sendResults(collectorId, collectorToken, plainResult);
        assertOk(plain);
        assertEquals(1, data(plain).get("accepted").asInt());
    }
    @Test
    @Order(19)
    void secretsAndTunnelSiteToken() {
        String t = admin();
        String viewer = loginToken("viewer1", USER_PASSWORD);
        // 无 setting:manage 权限 → 403
        assertError(get("/api/v1/secrets", viewer), 403, "NOP-2101");
        assertError(put("/api/v1/secrets", viewer, obj("ref", "secret://x", "value", "v")), 403, "NOP-2101");
        assertError(delete("/api/v1/secrets?ref=secret://x", viewer), 403, "NOP-2101");
        assertError(get("/api/v1/secrets", null), 401, "NOP-2001");

        ResponseEntity<JsonNode> empty = get("/api/v1/secrets", t);
        assertOk(empty);
        assertEquals(0, data(empty).size());

        // 校验：引用必须是 secret://，值不能为空
        assertError(put("/api/v1/secrets", t, obj("ref", "cred://local", "value", "v")), 400, "NOP-1001");
        assertError(put("/api/v1/secrets", t, obj("ref", "secret://../escape", "value", "v")), 400, "NOP-1001");
        assertError(put("/api/v1/secrets", t, obj("ref", "secret://tunnels/SZ/key", "value", "")), 400, "NOP-1001");
        assertError(put("/api/v1/secrets", t, obj()), 400, "NOP-1001");
        assertError(delete("/api/v1/secrets", t), 400, "NOP-1001");
        assertError(delete("/api/v1/secrets?ref=bad", t), 400, "NOP-1001");

        // 写入私钥与站点令牌：响应与列表不回显明文
        String keyPem = "-----BEGIN PRIVATE KEY-----\nSENSITIVE-KEY-MATERIAL\n-----END PRIVATE KEY-----";
        String siteToken = "site-token-SENSITIVE-0001";
        ResponseEntity<JsonNode> putKey = put("/api/v1/secrets", t, obj("ref", " secret://tunnels/SZ-IDC-02/key ", "value", keyPem));
        assertOk(putKey);
        assertEquals("secret://tunnels/SZ-IDC-02/key", data(putKey).get("ref").asText());
        assertEquals(1, data(putKey).get("kekVersion").asInt());
        assertFalse(putKey.getBody().toString().contains("SENSITIVE"));
        long firstUpdated = data(putKey).get("updatedAt").asLong();
        assertOk(put("/api/v1/secrets", t, obj("ref", "secret://tunnels/SZ-IDC-02/site-token", "value", siteToken)));
        ResponseEntity<JsonNode> upd = put("/api/v1/secrets", t, obj("ref", "secret://tunnels/SZ-IDC-02/key", "value", keyPem));
        assertOk(upd);
        assertTrue(data(upd).get("updatedAt").asLong() >= firstUpdated);

        ResponseEntity<JsonNode> list = get("/api/v1/secrets", t);
        assertOk(list);
        assertEquals(2, data(list).size());
        assertFalse(list.getBody().toString().contains("SENSITIVE"));
        String stored = jdbc.queryForObject("SELECT cipher_text FROM secret_ref WHERE ref = 'secret://tunnels/SZ-IDC-02/site-token'", String.class);
        assertFalse(stored.contains(siteToken), "库中只保存密文");
        assertTrue(stored.startsWith("v1:1:"));

        // 审计只记录引用，不记录明文
        Map<String, Object> auditRow = jdbc.queryForMap("SELECT action, object_type, object_id, \"before\", \"after\" FROM audit_log "
                + "WHERE action = 'secret.create' AND object_id = 'secret://tunnels/SZ-IDC-02/site-token' ORDER BY id DESC LIMIT 1");
        String auditText = String.valueOf(auditRow);
        assertFalse(auditText.contains(siteToken), "审计不得包含明文");
        assertTrue(auditText.contains("secret://tunnels/SZ-IDC-02/site-token"));

        // 站点 B 配置隧道站点令牌引用：非法引用 400，合法引用保存并回显引用本身
        ObjectNode badTunnel = obj("sshHost", "jumpserver-nat01", "sshPort", 20005, "sshUser", "tunnel",
                "keyRef", "secret://tunnels/SZ-IDC-02/key", "hostKeyFingerprint", "SHA256:abcdef",
                "siteTokenRef", "plain-token");
        assertError(put("/api/v1/sites/" + siteB, t, obj("accessMode", "ssh_tunnel", "tunnel", badTunnel)), 400, "NOP-1001");
        badTunnel.put("siteTokenRef", "secret://tunnels/SZ-IDC-02/site-token");
        ResponseEntity<JsonNode> okTunnel = put("/api/v1/sites/" + siteB, t, obj("accessMode", "ssh_tunnel", "tunnel", badTunnel));
        assertOk(okTunnel);
        assertEquals("secret://tunnels/SZ-IDC-02/site-token", data(okTunnel).get("tunnel").get("siteTokenRef").asText());

        // 隧道管理器 tick：测试环境未配置 netops.tunnel.ca-file → 配置错误状态，不尝试建链
        tunnelManager.tick();
        ResponseEntity<JsonNode> st = get("/api/v1/sites/" + siteB + "/status", t);
        assertOk(st);
        JsonNode ts = data(st).get("tunnelStatus");
        assertFalse(ts == null || ts.isNull(), "应返回隧道运行状态");
        assertEquals("CONFIG_ERROR", ts.get("state").asText());
        assertEquals("配置错误", ts.get("stateLabel").asText());
        assertTrue(ts.get("message").asText().contains("netops.tunnel.ca-file"), ts.get("message").asText());
        assertTrue(ts.get("localAddress").isNull());
        // 非隧道站点无运行状态
        ResponseEntity<JsonNode> stA = get("/api/v1/sites/" + siteA + "/status", t);
        assertTrue(data(stA).get("tunnelStatus") == null || data(stA).get("tunnelStatus").isNull());

        // 删除密钥
        assertOk(delete("/api/v1/secrets?ref=secret://tunnels/SZ-IDC-02/key", t));
        assertError(delete("/api/v1/secrets?ref=secret://tunnels/SZ-IDC-02/key", t), 404, "NOP-3001");
        assertEquals(1, data(get("/api/v1/secrets", t)).size());
    }
    @Test
    @Order(20)
    void staticWebHostingWithSpaFallback() {
        // 首页与静态资源无需登录即可获取（与后端同端口托管前端）
        ResponseEntity<String> index = rest.getForEntity("/", String.class);
        assertEquals(200, index.getStatusCode().value());
        assertTrue(index.getBody() != null && index.getBody().contains("NOP-WEB-SHELL"));
        ResponseEntity<String> asset = rest.getForEntity("/assets/app-abc123.js", String.class);
        assertEquals(200, asset.getStatusCode().value());
        assertTrue(asset.getBody() != null && asset.getBody().contains("nop-asset"));
        // SPA 路由（不带扩展名）回退到 index.html
        ResponseEntity<String> route = rest.getForEntity("/topology", String.class);
        assertEquals(200, route.getStatusCode().value());
        assertTrue(route.getBody() != null && route.getBody().contains("NOP-WEB-SHELL"));
        ResponseEntity<String> deep = rest.getForEntity("/settings/secrets", String.class);
        assertEquals(200, deep.getStatusCode().value());
        assertTrue(deep.getBody() != null && deep.getBody().contains("NOP-WEB-SHELL"));
        // 缺失的带扩展名静态资源不回退 → 404
        ResponseEntity<String> missing = rest.getForEntity("/assets/missing-xyz.js", String.class);
        assertEquals(404, missing.getStatusCode().value());
        assertFalse(missing.getBody() != null && missing.getBody().contains("NOP-WEB-SHELL"));
        // 接口路径：未认证仍返回 401 信封，不会回退到前端页面
        assertError(get("/api/v1/no-such-endpoint", null), 401, "NOP-2001");
        assertError(get("/api/v1/no-such-endpoint", admin()), 404, "NOP-3001");
        ResponseEntity<String> internal = rest.getForEntity("/internal/v1/no-such", String.class);
        assertNotEquals(200, internal.getStatusCode().value());
        assertFalse(internal.getBody() != null && internal.getBody().contains("NOP-WEB-SHELL"));
    }
}
