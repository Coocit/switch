package com.netops.platform.core.tunnel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

class TunnelManagerTest {

    private static final long T0 = 1_800_000_000_000L;
    private static final String FP = "SHA256:abcdefghijklmnopqrstuvwxyz0123456789ABCDEFG";

    @TempDir
    Path dir;
    private JdbcTemplate jdbc;
    private MutableClock clock;
    private SecretStore secrets;
    private FakeForwarder forwarder;
    private FakeClient client;
    private List<Event> events;
    private TunnelManager manager;

    /** 可手动推进的时钟。 */
    static final class MutableClock extends Clock {
        long millis;

        MutableClock(long millis) {
            this.millis = millis;
        }

        void advance(long ms) {
            millis += ms;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis);
        }

        @Override
        public long millis() {
            return millis;
        }
    }

    static final class FakeForward implements SshForwarder.Forward {
        boolean open = true;
        boolean closed;

        @Override
        public InetSocketAddress localAddress() {
            return new InetSocketAddress("127.0.0.1", 18443);
        }

        @Override
        public boolean isOpen() {
            return open && !closed;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    static final class FakeForwarder implements SshForwarder {
        final List<FakeForward> opened = new ArrayList<>();
        final List<String> keys = new ArrayList<>();
        String failWith;

        @Override
        public Forward open(TunnelConfig config, String privateKeyPem, Duration timeout) throws TunnelException {
            keys.add(privateKeyPem);
            if (failWith != null) {
                throw new TunnelException(failWith);
            }
            FakeForward f = new FakeForward();
            opened.add(f);
            return f;
        }
    }

    static final class FakeClient implements EdgeSyncClient {
        final Deque<Object> script = new ArrayDeque<>();
        final List<Map<String, Object>> requests = new ArrayList<>();
        final List<String> tokens = new ArrayList<>();
        String notReady;
        EdgeSyncResponse fallback;

        @Override
        public String notReadyReason() {
            return notReady;
        }

        @Override
        public EdgeSyncResponse sync(InetSocketAddress address, String siteToken, Map<String, Object> request, Duration timeout)
                throws TunnelException {
            requests.add(request);
            tokens.add(siteToken);
            Object next = script.isEmpty() ? fallback : script.poll();
            if (next instanceof TunnelException e) {
                throw e;
            }
            return (EdgeSyncResponse) next;
        }
    }

    @BeforeEach
    void setUp() {
        jdbc = TestDatabase.open(dir, "tunnel.db");
        clock = new MutableClock(T0);
        TestDatabase.insertSite(jdbc, "s-t1", "SH-BROKER-01", "ssh_tunnel");
        TestDatabase.insertDevice(jdbc, "d-1", "s-t1", "券商核心交换机", "10.20.0.1", "S5735", "generic-snmp");
        insertTunnel("s-t1", FP, "secret://tunnels/SH-BROKER-01/key", "secret://tunnels/SH-BROKER-01/site-token", true);
        secrets = new SecretStore(jdbc, SecretCipher.fromBase64(SecretCipher.generateKeyBase64(), 1), clock);
        secrets.put("secret://tunnels/SH-BROKER-01/key", "PRIVATE-KEY-PEM");
        secrets.put("secret://tunnels/SH-BROKER-01/site-token", "site-token-value");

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
        forwarder = new FakeForwarder();
        client = new FakeClient();
        manager = new TunnelManager(new TunnelRepository(jdbc), secrets, forwarder, client, dispatcher, ingestor,
                new CollectorService(jdbc, clock), bus, clock,
                new TunnelManager.Settings(15_000L, Duration.ofSeconds(1), Duration.ofSeconds(1), 5, 2_000L, 60_000L));
    }

    private void insertTunnel(String siteId, String fp, String keyRef, String tokenRef, boolean enabled) {
        jdbc.update("INSERT INTO site_tunnel (id, site_id, direction, ssh_host, ssh_port, ssh_user, key_ref, host_key_fingerprint, "
                        + "local_bind, remote_forward, keepalive_interval_sec, keepalive_count_max, enabled, created_at, updated_at, site_token_ref) "
                        + "VALUES (?, ?, 'center_dials', 'jumpserver-nat01', 22022, 'tunnel', ?, ?, '127.0.0.1:18443', '127.0.0.1:8443', 30, 3, ?, 0, 0, ?)",
                "tn-" + siteId, siteId, keyRef, fp, enabled ? 1 : 0, tokenRef);
    }

    private EdgeSyncResponse response(long serverTime, boolean hasMore, ResultPayload... results) {
        return new EdgeSyncResponse(true, serverTime, "edge-1", "s-t1", "0.1.0-m0.5", "STANDARD",
                new EdgeSyncResponse.Queue(results.length, 512L), serverTime, null, List.of(results), hasMore);
    }

    private ResultPayload uptime(long collectedAt) {
        return new ResultPayload("result/v0", "j-d-1", "s-t1", "d-1", collectedAt,
                List.of(new ResultPayload.ResultValue("1.3.6.1.2.1.1.3.0", null, "timeticks", 12345)), false, null);
    }

    private TunnelStatus status() {
        return manager.status("s-t1").orElseThrow();
    }

    @Test
    void healthySyncDrainsBacklogIngestsAndRegistersCollector() {
        client.script.add(response(T0, true, uptime(T0 - 60_000), uptime(T0 - 30_000)));
        client.script.add(response(T0, false, uptime(T0 - 1_000)));
        manager.tick();

        TunnelStatus st = status();
        assertEquals(TunnelState.HEALTHY, st.state());
        assertEquals("正常", st.stateLabel());
        assertEquals(1, forwarder.opened.size());
        assertEquals(List.of("PRIVATE-KEY-PEM"), forwarder.keys);
        assertEquals(2, client.requests.size(), "hasMore 时应在同一轮内继续拉取");
        assertEquals(List.of("site-token-value", "site-token-value"), client.tokens);
        assertEquals(3, st.lastAccepted());
        assertEquals("127.0.0.1:18443", st.localAddress());
        assertEquals(0L, st.clockSkewMs());
        assertFalse(st.clockSkewWarning());

        Map<String, Object> req = client.requests.get(0);
        assertEquals(T0, req.get("serverTime"));
        assertNotNull(req.get("policyVersion"));
        assertTrue(((Map<?, ?>) req.get("policy")).containsKey("slotParams"));
        assertEquals(1, ((List<?>) req.get("jobs")).size(), "应下发站点全部作业");

        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM metric_point WHERE device_id = 'd-1' AND metric = 'sys_uptime'", Integer.class));
        assertEquals("online", jdbc.queryForObject("SELECT last_status FROM device WHERE id = 'd-1'", String.class));
        Map<String, Object> collector = jdbc.queryForMap("SELECT name, status, version, queue_count, token_hash, last_ip FROM collector WHERE site_id = 's-t1'");
        assertEquals("tunnel-SH-BROKER-01", collector.get("name"));
        assertEquals("online", collector.get("status"));
        assertEquals("0.1.0-m0.5", collector.get("version"));
        assertNull(collector.get("token_hash"), "隧道采集器不应持有长期令牌");
        assertEquals("ssh:jumpserver-nat01", collector.get("last_ip"));

        List<Event> tunnelEvents = events.stream().filter(e -> Topics.SITE_TUNNEL.equals(e.topic())).toList();
        assertEquals(List.of("CONNECTING", "HEALTHY"), tunnelEvents.stream().map(e -> e.payload().get("state")).toList());

        // 同步间隔未到不重复同步；到期后再次同步，采集器记录复用
        client.fallback = response(T0, false);
        clock.advance(5_000);
        manager.tick();
        assertEquals(2, client.requests.size());
        clock.advance(10_000);
        manager.tick();
        assertEquals(3, client.requests.size());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM collector WHERE site_id = 's-t1'", Integer.class));
        String log = events.toString() + manager.statuses();
        assertFalse(log.contains("PRIVATE-KEY-PEM") || log.contains("site-token-value"), "事件与状态不得包含凭据");
    }

    @Test
    void drainStopsAtMaxRounds() {
        client.fallback = response(T0, true, uptime(T0));
        manager.tick();
        assertEquals(5, client.requests.size(), "单轮最多拉取 maxDrainRounds 次");
        assertEquals(1, status().lastAccepted(), "同一 collectedAt 重复送达只入库一次");
        assertEquals(4, status().lastDuplicate());
        // hasMore 仍为真：下一轮立即继续拉取，结果全部判重
        manager.tick();
        assertEquals(10, client.requests.size());
        assertEquals(0, status().lastAccepted());
        assertEquals(5, status().lastDuplicate());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM metric_point WHERE device_id = 'd-1' AND metric = 'sys_uptime'", Integer.class));
    }

    @Test
    void clockSkewBeyondThresholdIsFlagged() {
        client.script.add(response(T0 + 5_000, false));
        manager.tick();
        TunnelStatus st = status();
        assertEquals(TunnelState.HEALTHY, st.state());
        assertEquals(5_000L, st.clockSkewMs());
        assertTrue(st.clockSkewWarning());
        assertTrue(st.message().contains("时钟偏差 5000 ms"), st.message());
        assertEquals(5_000L, jdbc.queryForObject("SELECT clock_skew_ms FROM collector WHERE site_id = 's-t1'", Long.class));
    }

    @Test
    void syncFailuresDegradeThenDisconnectAndReconnectWithBackoff() {
        client.script.add(response(T0, false));
        manager.tick();
        assertEquals(TunnelState.HEALTHY, status().state());

        client.fallback = null;
        for (int i = 1; i <= 2; i++) {
            client.script.add(new TunnelException("经隧道访问采集器失败：ConnectException"));
            clock.advance(15_000);
            manager.tick();
            assertEquals(TunnelState.DEGRADED, status().state());
            assertEquals(i, status().consecutiveFailures());
        }
        client.script.add(new TunnelException("经隧道访问采集器失败：ConnectException"));
        clock.advance(15_000);
        manager.tick();
        TunnelStatus down = status();
        assertEquals(TunnelState.DOWN, down.state());
        assertTrue(down.message().contains("同步连续失败 3 次"), down.message());
        assertTrue(forwarder.opened.get(0).closed, "达到 keepaliveCountMax 应断开转发");
        assertEquals(clock.millis() + 2_000, down.nextRetryAt());

        clock.advance(1_000);
        manager.tick();
        assertEquals(1, forwarder.opened.size(), "退避期内不重连");
        client.script.add(response(clock.millis() + 2_000, false, uptime(T0 + 50_000)));
        clock.advance(1_000);
        manager.tick();
        assertEquals(2, forwarder.opened.size());
        assertEquals(TunnelState.HEALTHY, status().state());
        assertEquals(1, status().reconnects());
        assertEquals(0, status().consecutiveFailures());
    }

    @Test
    void connectFailureBacksOffExponentially() {
        forwarder.failWith = "无法连接 jumpserver-nat01:22022：Connection refused";
        manager.tick();
        assertEquals(TunnelState.DOWN, status().state());
        assertEquals("无法连接 jumpserver-nat01:22022：Connection refused", status().message());
        assertEquals(T0 + 2_000, status().nextRetryAt());
        clock.advance(2_000);
        manager.tick();
        assertEquals(clock.millis() + 4_000, status().nextRetryAt());
        assertEquals(2, forwarder.keys.size());
        assertEquals(60_000L, manager.backoffMs(10));
        assertEquals(60_000L, manager.backoffMs(100));
        assertEquals(2_000L, manager.backoffMs(0));
    }

    @Test
    void droppedForwardIsDetected() {
        client.fallback = response(T0, false);
        manager.tick();
        forwarder.opened.get(0).open = false;
        manager.tick();
        assertEquals(TunnelState.DOWN, status().state());
        assertTrue(status().message().startsWith("SSH 连接已断开"));
        assertNull(status().localAddress());
    }

    @Test
    void configErrorsFailClosed() {
        jdbc.update("UPDATE site_tunnel SET host_key_fingerprint = NULL");
        manager.tick();
        assertEquals(TunnelState.CONFIG_ERROR, status().state());
        assertTrue(status().message().contains("主机指纹"));
        assertTrue(forwarder.keys.isEmpty(), "配置错误时不得尝试建链");

        jdbc.update("UPDATE site_tunnel SET host_key_fingerprint = ?, key_ref = 'secret://missing'", FP);
        manager.tick();
        assertTrue(status().message().contains("SSH 私钥引用不存在"), status().message());

        jdbc.update("UPDATE site_tunnel SET key_ref = 'secret://tunnels/SH-BROKER-01/key', site_token_ref = NULL");
        manager.tick();
        assertTrue(status().message().contains("站点令牌引用"), status().message());

        jdbc.update("UPDATE site_tunnel SET site_token_ref = 'secret://tunnels/SH-BROKER-01/site-token', direction = 'edge_reverse'");
        manager.tick();
        assertTrue(status().message().contains("center_dials"), status().message());

        jdbc.update("UPDATE site_tunnel SET direction = 'center_dials', local_bind = 'bad'");
        manager.tick();
        assertTrue(status().message().contains("localBind"), status().message());

        jdbc.update("UPDATE site_tunnel SET local_bind = '127.0.0.1:18443'");
        client.notReady = "未配置隧道 TLS 信任（netops.tunnel.ca-file），拒绝建立隧道";
        manager.tick();
        assertEquals(client.notReady, status().message());
        assertTrue(forwarder.keys.isEmpty());

        client.notReady = null;
        jdbc.update("UPDATE site_tunnel SET enabled = 0");
        manager.tick();
        assertEquals(TunnelState.DISABLED, status().state());
    }

    @Test
    void configChangeRebuildsAndRemovalCleansUp() {
        client.fallback = response(T0, false);
        manager.tick();
        assertEquals(1, forwarder.opened.size());
        jdbc.update("UPDATE site_tunnel SET ssh_port = 22023");
        manager.tick();
        assertTrue(forwarder.opened.get(0).closed);
        assertEquals(2, forwarder.opened.size());
        assertEquals(TunnelState.HEALTHY, status().state());

        jdbc.update("UPDATE site SET access_mode = 'direct' WHERE id = 's-t1'");
        manager.tick();
        assertTrue(forwarder.opened.get(1).closed);
        assertTrue(manager.status("s-t1").isEmpty());
        assertTrue(manager.statuses().isEmpty());
    }

    @Test
    void closeShutsDownForwards() {
        client.fallback = response(T0, false);
        manager.tick();
        manager.close();
        assertTrue(forwarder.opened.get(0).closed);
    }

    @Test
    void parseHostPortAndConfigDefaults() {
        assertEquals(new TunnelConfig.HostPort("127.0.0.1", 18443), TunnelConfig.parseHostPort(" 127.0.0.1:18443 ", "f"));
        assertEquals(new TunnelConfig.HostPort("::1", 0), TunnelConfig.parseHostPort("[::1]:0", "f"));
        for (String bad : new String[]{null, "", "host", ":80", "host:", "host:x", "host:70000"}) {
            try {
                TunnelConfig.parseHostPort(bad, "localBind");
                throw new AssertionError("应拒绝：" + bad);
            } catch (IllegalArgumentException e) {
                assertTrue(e.getMessage().contains("localBind"));
            }
        }
        TunnelConfig cfg = new TunnelConfig("s", "C", "t", "center_dials", "h", 22, "u", null, null, " ", null, 0, 0, true, null);
        assertEquals("127.0.0.1:18443", cfg.localBind());
        assertEquals("127.0.0.1:8443", cfg.remoteForward());
        assertEquals(30, cfg.keepaliveIntervalSec());
        assertEquals(3, cfg.keepaliveCountMax());
    }
}
