package com.netops.platform.core.tunnel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.netops.platform.core.alarm.AlarmService;
import com.netops.platform.core.collector.CollectorService;
import com.netops.platform.core.collector.DeviceProfileResolver;
import com.netops.platform.core.collector.JobDispatcher;
import com.netops.platform.core.collector.ResultIngestor;
import com.netops.platform.core.collector.ResultPayload;
import com.netops.platform.core.event.Event;
import com.netops.platform.core.event.EventBus;
import com.netops.platform.core.event.Topics;
import com.netops.platform.core.monitor.MonitorService;
import com.netops.platform.core.profile.JobCompiler;
import com.netops.platform.core.profile.ProfileService;
import com.netops.platform.core.schedule.PolicyRepository;
import com.netops.platform.core.schedule.SlotPolicyService;
import com.netops.platform.core.security.SecretCipher;
import com.netops.platform.core.security.SecretStore;
import com.netops.platform.core.support.TestDatabase;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.PublicKey;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.forward.AcceptAllForwardingFilter;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 隧道全链路端到端测试（不依赖外网与真实设备）：
 * TunnelManager → 真实 MinaSshForwarder（进程内 MINA sshd，SSH 公钥认证 + 本地端口转发）→ 真实 HttpsEdgeSyncClient（TLS 证书链校验）
 * → 进程内 HTTPS 模拟采集器回环服务（/internal/v1/sync + X-Site-Token）→ 真实 ResultIngestor 入库。
 *
 * <p>覆盖：建链同步与 hasMore 补传入库、采集器登记、时钟偏差检测、采集器异常（连续失败断开重连）后恢复并补传积压结果。
 */
class TunnelEndToEndTest {

    private static final long T0 = 1_800_000_000_000L;
    private static final String KEY_REF = "secret://tunnels/SH-BROKER-01/key";
    private static final String TOKEN_REF = "secret://tunnels/SH-BROKER-01/site-token";
    private static final String SITE_TOKEN = "site-token-e2e-0001";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String PASS = "changeit";

    @TempDir
    static Path certDir;
    private static Path edgeStore;
    private static Path edgeCa;

    @TempDir
    Path dir;

    private JdbcTemplate jdbc;
    private TunnelManagerTest.MutableClock clock;
    private SecretStore secrets;
    private List<Event> events;
    private TunnelManager manager;
    private SshServer sshd;
    private KeyPair clientKey;
    private HttpsServer https;
    private final Deque<Object> script = new ArrayDeque<>();
    private final AtomicReference<String> seenToken = new AtomicReference<>();
    private final AtomicReference<JsonNode> seenBody = new AtomicReference<>();
    private final AtomicReference<String> defaultResponse = new AtomicReference<>();

    static void keytool(String... args) throws Exception {
        String exe = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        List<String> cmd = new ArrayList<>();
        cmd.add(exe);
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (p.waitFor() != 0) {
            throw new IllegalStateException("keytool 失败：" + out);
        }
    }

    @BeforeAll
    static void certs() throws Exception {
        edgeStore = certDir.resolve("edge.p12");
        keytool("-genkeypair", "-alias", "edge", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=netops-edge-loopback",
                "-validity", "2", "-keystore", edgeStore.toString(), "-storetype", "PKCS12", "-storepass", PASS, "-keypass", PASS);
        edgeCa = certDir.resolve("edge-ca.pem");
        keytool("-exportcert", "-rfc", "-alias", "edge", "-keystore", edgeStore.toString(), "-storetype", "PKCS12",
                "-storepass", PASS, "-file", edgeCa.toString());
    }

    @BeforeEach
    void setUp() throws Exception {
        jdbc = TestDatabase.open(dir, "tunnel-e2e.db");
        clock = new TunnelManagerTest.MutableClock(T0);
        TestDatabase.insertSite(jdbc, "s-t1", "SH-BROKER-01", "ssh_tunnel");
        TestDatabase.insertDevice(jdbc, "d-1", "s-t1", "券商核心交换机", "10.20.0.1", "S5735", "generic-snmp");

        clientKey = MinaSshForwarderTest.rsaKey();
        PublicKey allowed = clientKey.getPublic();
        sshd = SshServer.setUpDefaultServer();
        sshd.setHost("127.0.0.1");
        sshd.setPort(0);
        SimpleGeneratorHostKeyProvider hostKeys = new SimpleGeneratorHostKeyProvider(dir.resolve("host.ser"));
        hostKeys.setAlgorithm("EC");
        sshd.setKeyPairProvider(hostKeys);
        sshd.setPublickeyAuthenticator((user, key, session) -> "tunnel".equals(user) && key.equals(allowed));
        sshd.setForwardingFilter(AcceptAllForwardingFilter.INSTANCE);
        sshd.start();
        String fingerprint = MinaSshForwarder.fingerprint(hostKeys.loadKeys(null).iterator().next().getPublic());

        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(edgeStore)) {
            ks.load(in, PASS.toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, PASS.toCharArray());
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        https = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        https.setHttpsConfigurator(new HttpsConfigurator(ctx));
        https.createContext("/internal/v1/sync", ex -> {
            seenToken.set(ex.getRequestHeaders().getFirst("X-Site-Token"));
            seenBody.set(MAPPER.readTree(ex.getRequestBody()));
            Object next = script.isEmpty() ? defaultResponse.get() : script.poll();
            int status = 200;
            String body;
            if (next instanceof Integer code) {
                status = code;
                body = "{\"code\":\"NOP-5000\",\"message\":\"模拟采集器暂不可用\",\"data\":null,\"traceId\":\"t-e2e\"}";
            } else {
                body = String.valueOf(next);
            }
            byte[] out = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        https.start();

        jdbc.update("INSERT INTO site_tunnel (id, site_id, direction, ssh_host, ssh_port, ssh_user, key_ref, host_key_fingerprint, "
                        + "local_bind, remote_forward, keepalive_interval_sec, keepalive_count_max, enabled, created_at, updated_at, site_token_ref) "
                        + "VALUES ('tn-1', 's-t1', 'center_dials', '127.0.0.1', ?, 'tunnel', ?, ?, '127.0.0.1:0', ?, 5, 2, 1, 0, 0, ?)",
                sshd.getPort(), KEY_REF, fingerprint, "127.0.0.1:" + https.getAddress().getPort(), TOKEN_REF);
        secrets = new SecretStore(jdbc, SecretCipher.fromBase64(SecretCipher.generateKeyBase64(), 1), clock);
        secrets.put(KEY_REF, MinaSshForwarderTest.pkcs8Pem(clientKey));
        secrets.put(TOKEN_REF, SITE_TOKEN);

        EventBus bus = new EventBus();
        events = new ArrayList<>();
        bus.subscribe(Topics.ALL, events::add);
        AlarmService alarms = new AlarmService(jdbc, bus);
        PolicyRepository policies = new PolicyRepository(jdbc);
        MonitorService monitor = new MonitorService(jdbc, bus, alarms, new SlotPolicyService(), (code, date) -> Optional.empty(),
                policies, 90_000L, 86_400_000L);
        DeviceProfileResolver resolver = new DeviceProfileResolver(new ProfileService());
        ResultIngestor ingestor = new ResultIngestor(jdbc, resolver, monitor);
        JobDispatcher dispatcher = new JobDispatcher(jdbc, resolver, new JobCompiler(), new SlotPolicyService(),
                (code, date) -> Optional.empty(), policies);
        HttpsEdgeSyncClient client = new HttpsEdgeSyncClient(MAPPER, edgeCa, false, Duration.ofSeconds(5));
        manager = new TunnelManager(new TunnelRepository(jdbc), secrets, new MinaSshForwarder(), client, dispatcher, ingestor,
                new CollectorService(jdbc, clock), bus, clock,
                new TunnelManager.Settings(15_000L, Duration.ofSeconds(10), Duration.ofSeconds(5), 5, 2_000L, 60_000L));
        defaultResponse.set(ok(T0, false));
    }

    @AfterEach
    void tearDown() throws Exception {
        if (manager != null) {
            manager.close();
        }
        if (https != null) {
            https.stop(0);
        }
        if (sshd != null && sshd.isStarted()) {
            sshd.stop(true);
        }
    }

    private static ResultPayload uptime(long collectedAt) {
        return new ResultPayload("result/v0", "j-d-1", "s-t1", "d-1", collectedAt,
                List.of(new ResultPayload.ResultValue("1.3.6.1.2.1.1.3.0", null, "timeticks", 12345)), false, null);
    }

    /** 构造模拟采集器的统一应答信封（data 与边缘端 TunnelSyncResponse 字段一致）。 */
    private static String ok(long serverTime, boolean hasMore, ResultPayload... results) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"code\":\"OK\",\"message\":\"success\",\"traceId\":\"t-e2e\",\"data\":{")
                .append("\"ok\":true,\"serverTime\":").append(serverTime)
                .append(",\"collectorId\":\"edge-1\",\"siteId\":\"s-t1\",\"version\":\"0.1.0-m0.5\",\"slot\":\"NIGHT\"")
                .append(",\"queue\":{\"count\":").append(results.length).append(",\"bytes\":512}")
                .append(",\"lastCollectedAt\":").append(serverTime)
                .append(",\"clockSkewHint\":null,\"hasMore\":").append(hasMore).append(",\"results\":[");
        for (int i = 0; i < results.length; i++) {
            ResultPayload r = results[i];
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"protocol\":\"").append(r.protocol()).append("\",\"jobId\":\"").append(r.jobId())
                    .append("\",\"siteId\":\"").append(r.siteId()).append("\",\"deviceId\":\"").append(r.deviceId())
                    .append("\",\"collectedAt\":").append(r.collectedAt()).append(",\"truncated\":false,\"error\":null,\"values\":[");
            for (int j = 0; j < r.values().size(); j++) {
                ResultPayload.ResultValue v = r.values().get(j);
                if (j > 0) {
                    sb.append(',');
                }
                sb.append("{\"oid\":\"").append(v.oid()).append("\",\"index\":null,\"type\":\"").append(v.type())
                        .append("\",\"value\":").append(v.value()).append('}');
            }
            sb.append("]}");
        }
        sb.append("]}}");
        return sb.toString();
    }

    private TunnelStatus status() {
        return manager.status("s-t1").orElseThrow();
    }

    @Test
    void syncsThroughRealSshTunnelAndIngestsResults() {
        script.add(ok(T0, true, uptime(T0 - 60_000), uptime(T0 - 30_000)));
        script.add(ok(T0, false, uptime(T0 - 1_000)));
        manager.tick();

        TunnelStatus st = status();
        assertEquals(TunnelState.HEALTHY, st.state(), st.message());
        assertEquals("正常", st.stateLabel());
        assertNotNull(st.localAddress(), "应通过 SSH 本地转发端口访问采集器");
        assertTrue(st.localAddress().startsWith("127.0.0.1:") && !st.localAddress().endsWith(":0"), st.localAddress());
        assertEquals(3, st.lastAccepted(), "首轮 hasMore=true 应连续拉取并入库 3 条");
        assertEquals(0L, st.clockSkewMs());
        assertFalse(st.clockSkewWarning());

        // 采集器实际收到的站点令牌与作业快照
        assertEquals(SITE_TOKEN, seenToken.get());
        JsonNode req = seenBody.get();
        assertEquals(T0, req.get("serverTime").asLong());
        assertTrue(req.get("policy").has("slotParams"));
        assertEquals(1, req.get("jobs").size(), "应下发站点全部作业");
        assertEquals("10.20.0.1", req.get("jobs").get(0).get("target").asText());

        // 结果已入库、设备置为在线、隧道采集器登记在线
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM metric_point WHERE device_id = 'd-1' AND metric = 'sys_uptime'", Integer.class));
        assertEquals("online", jdbc.queryForObject("SELECT last_status FROM device WHERE id = 'd-1'", String.class));
        Map<String, Object> collector = jdbc.queryForMap("SELECT name, status, version, last_ip FROM collector WHERE site_id = 's-t1'");
        assertEquals("tunnel-SH-BROKER-01", collector.get("name"));
        assertEquals("online", collector.get("status"));
        assertEquals("ssh:127.0.0.1", collector.get("last_ip"));

        List<Object> states = events.stream().filter(e -> Topics.SITE_TUNNEL.equals(e.topic()))
                .map(e -> e.payload().get("state")).toList();
        assertEquals(List.of("CONNECTING", "HEALTHY"), states);
        String log = events.toString() + manager.statuses() + st.message();
        assertFalse(log.contains(SITE_TOKEN) || log.contains("BEGIN PRIVATE KEY"), "事件与状态不得包含凭据");

        // 同步间隔内不重复同步；到期后经同一隧道再次同步（无新结果）
        clock.advance(5_000);
        manager.tick();
        assertEquals(3, status().lastAccepted(), "未到期不应重复同步，最近统计保持不变");
        clock.advance(10_000);
        manager.tick();
        assertEquals(TunnelState.HEALTHY, status().state());
        assertEquals(0, status().lastAccepted(), "到期后再次同步为空结果");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM collector WHERE site_id = 's-t1'", Integer.class));
    }

    @Test
    void detectsClockSkewBeyondThreshold() {
        // 采集器时间比中心快 5 秒，超过 2000 ms 阈值
        defaultResponse.set(ok(T0 + 5_000, false, uptime(T0 - 1_000)));
        manager.tick();

        TunnelStatus st = status();
        assertEquals(TunnelState.HEALTHY, st.state());
        assertEquals(5_000L, st.clockSkewMs());
        assertTrue(st.clockSkewWarning());
        assertTrue(st.message().contains("时钟偏差"), st.message());
        assertTrue(st.message().contains("5000 ms"), st.message());
    }

    @Test
    void degradesThenDisconnectsAndDrainsBacklogAfterEdgeRecovers() {
        // 首次同步正常
        defaultResponse.set(ok(T0, false, uptime(T0 - 1_000)));
        manager.tick();
        assertEquals(TunnelState.HEALTHY, status().state());
        String firstAddress = status().localAddress();

        // 采集器故障：连续 2 次（keepaliveCountMax=2）同步失败 → 先 DEGRADED，后断开 DOWN 并退避重连
        script.add(503);
        script.add(503);
        clock.advance(15_000);
        manager.tick();
        assertEquals(TunnelState.DEGRADED, status().state());
        assertTrue(status().message().contains("同步失败（第 1 次）"), status().message());
        assertEquals(1, status().consecutiveFailures());

        clock.advance(15_000);
        manager.tick();
        assertEquals(TunnelState.DOWN, status().state());
        assertTrue(status().message().contains("已断开重连"), status().message());
        assertNotNull(status().nextRetryAt(), "断开后应安排重试时间");

        // 退避未到期：不重连
        clock.advance(1_000);
        manager.tick();
        assertEquals(TunnelState.DOWN, status().state());

        // 采集器恢复：退避到期后经新建的 SSH 隧道重连，并补传积压结果
        defaultResponse.set(ok(clock.millis(), false, uptime(clock.millis() - 500), uptime(clock.millis() - 400)));
        clock.advance(2_000);
        manager.tick();
        TunnelStatus st = status();
        assertEquals(TunnelState.HEALTHY, st.state(), st.message());
        assertEquals(2, st.lastAccepted(), "恢复后应补传并入库积压结果");
        assertNotNull(st.localAddress());
        assertFalse(firstAddress.equals(st.localAddress()) && st.reconnects() < 1, "应记录重连次数");
        assertTrue(st.reconnects() >= 1, "重连次数应递增");
        // 首次同步 1 条 + 恢复后补传 2 条 = 3 条入库
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM metric_point WHERE device_id = 'd-1' AND metric = 'sys_uptime'", Integer.class));

        // 同一批结果再次送达（边缘端未确认重发）按 collectedAt 幂等去重
        defaultResponse.set(ok(clock.millis(), false, uptime(T0 + 30_500)));
        clock.advance(15_000);
        manager.tick();
        assertEquals(TunnelState.HEALTHY, status().state());
        assertEquals(0, status().lastAccepted());
        assertEquals(1, status().lastDuplicate());
    }
}
