package com.netops.platform.core.tunnel;

import com.netops.platform.core.collector.CollectorService;
import com.netops.platform.core.collector.IngestOutcome;
import com.netops.platform.core.collector.JobDispatcher;
import com.netops.platform.core.collector.ResultIngestor;
import com.netops.platform.core.collector.ResultPayload;
import com.netops.platform.core.collector.SiteDispatch;
import com.netops.platform.core.event.Event;
import com.netops.platform.core.event.EventBus;
import com.netops.platform.core.event.Topics;
import com.netops.platform.core.security.SecretStore;
import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 中心隧道管理器（ssh_tunnel / center_dials，见 04 HLD 与 13 部署手册 §4.5）。
 *
 * <p>由调度线程周期调用 {@link #tick()}：
 * <ol>
 *   <li>按数据库中的隧道配置对账：新增建链、配置变化重建、删除 / 停用断开；</li>
 *   <li>建链：从 {@link SecretStore} 解密私钥与站点令牌，经 {@link SshForwarder} 建立 SSH {@code -L} 转发（主机指纹 fail closed）；</li>
 *   <li>同步：按间隔经转发端口调用采集器 {@code /internal/v1/sync}，下发档位策略与完整作业快照，取回结果入库；
 *       {@code hasMore} 为真时在同一轮内连续拉取（断隧道恢复后的补传），单轮上限 {@code maxDrainRounds} 次；</li>
 *   <li>代为登记采集器心跳（版本、档位、队列积压、时钟偏差），偏差超过阈值标记告警；</li>
 *   <li>失败处理：同步连续失败未达 keepaliveCountMax 为 DEGRADED，达到后断开转发转 DOWN；建链失败按 2、4、8…60 秒退避重连。</li>
 * </ol>
 * 状态变化通过 {@code site.tunnel} 事件推送。凭据只在建链 / 同步的瞬间使用，不写日志、不进状态。
 */
public class TunnelManager implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(TunnelManager.class);

    /** 运行参数。 */
    public record Settings(long syncIntervalMs, Duration connectTimeout, Duration requestTimeout, int maxDrainRounds,
                           long clockSkewWarnMs, long maxBackoffMs) {
        public static Settings defaults() {
            return new Settings(15_000L, Duration.ofSeconds(10), Duration.ofSeconds(15), 20, 2_000L, 60_000L);
        }
    }

    private final TunnelRepository repository;
    private final SecretStore secrets;
    private final SshForwarder forwarder;
    private final EdgeSyncClient client;
    private final JobDispatcher dispatcher;
    private final ResultIngestor ingestor;
    private final CollectorService collectors;
    private final EventBus events;
    private final Clock clock;
    private final Settings settings;

    private final Map<String, Session> sessions = new HashMap<>();
    private final Map<String, TunnelStatus> statuses = new ConcurrentHashMap<>();

    public TunnelManager(TunnelRepository repository, SecretStore secrets, SshForwarder forwarder, EdgeSyncClient client,
                         JobDispatcher dispatcher, ResultIngestor ingestor, CollectorService collectors, EventBus events,
                         Clock clock, Settings settings) {
        this.repository = repository;
        this.secrets = secrets;
        this.forwarder = forwarder;
        this.client = client;
        this.dispatcher = dispatcher;
        this.ingestor = ingestor;
        this.collectors = collectors;
        this.events = events;
        this.clock = clock;
        this.settings = settings == null ? Settings.defaults() : settings;
    }

    /** 站点当前隧道状态；非隧道站点或尚未对账时返回空。 */
    public Optional<TunnelStatus> status(String siteId) {
        return Optional.ofNullable(statuses.get(siteId));
    }

    /** 全部隧道状态。 */
    public Collection<TunnelStatus> statuses() {
        return List.copyOf(statuses.values());
    }

    /** 周期对账与同步（单线程调用）。 */
    public synchronized void tick() {
        List<TunnelConfig> configs;
        try {
            configs = repository.loadAll();
        } catch (RuntimeException e) {
            log.warn("读取隧道配置失败，本轮跳过：{}", e.toString());
            return;
        }
        Map<String, TunnelConfig> byId = new LinkedHashMap<>();
        for (TunnelConfig c : configs) {
            byId.put(c.siteId(), c);
        }
        for (String siteId : new ArrayList<>(sessions.keySet())) {
            if (!byId.containsKey(siteId)) {
                Session removed = sessions.remove(siteId);
                removed.closeForward();
                statuses.remove(siteId);
                log.info("隧道已移除：siteId={}", siteId);
            }
        }
        for (TunnelConfig cfg : byId.values()) {
            Session s = sessions.computeIfAbsent(cfg.siteId(), id -> new Session(cfg));
            if (!s.config.signature().equals(cfg.signature())) {
                log.info("隧道配置已变化，重建：site={}", cfg.siteCode());
                s.closeForward();
                s.reset(cfg);
            }
            try {
                step(s);
            } catch (RuntimeException e) {
                // 单个站点的异常不影响其他站点
                log.warn("隧道处理异常：site={}，原因={}", cfg.siteCode(), e.toString());
                s.closeForward();
                s.failures++;
                s.nextRetryAt = clock.millis() + backoffMs(s.failures);
                update(s, TunnelState.DOWN, "内部错误：" + e.getClass().getSimpleName());
            }
        }
    }

    private void step(Session s) {
        TunnelConfig cfg = s.config;
        long now = clock.millis();
        if (!cfg.enabled()) {
            s.closeForward();
            update(s, TunnelState.DISABLED, "隧道配置已停用");
            return;
        }
        String configError = validate(cfg);
        if (configError != null) {
            s.closeForward();
            update(s, TunnelState.CONFIG_ERROR, configError);
            return;
        }
        if (s.forward != null && !s.forward.isOpen()) {
            s.closeForward();
            s.failures++;
            s.nextRetryAt = now + backoffMs(s.failures);
            update(s, TunnelState.DOWN, "SSH 连接已断开，" + backoffMs(s.failures) / 1000 + " 秒后重连");
            return;
        }
        if (s.forward == null) {
            if (now < s.nextRetryAt) {
                return;
            }
            connect(s);
            if (s.forward == null) {
                return;
            }
        }
        if (now >= s.nextSyncAt) {
            sync(s);
        }
    }

    private String validate(TunnelConfig cfg) {
        if (!TunnelConfig.DIRECTION_CENTER_DIALS.equals(cfg.direction())) {
            return "M0 仅支持 center_dials（中心拨入）方向，当前为 " + cfg.direction();
        }
        if (cfg.hostKeyFingerprint() == null || cfg.hostKeyFingerprint().isBlank()) {
            return "未配置主机指纹（hostKeyFingerprint），拒绝建立隧道";
        }
        if (cfg.keyRef() == null || cfg.keyRef().isBlank()) {
            return "未配置 SSH 私钥引用（keyRef）";
        }
        if (!secrets.exists(cfg.keyRef())) {
            return "SSH 私钥引用不存在：" + cfg.keyRef() + "（请先在系统设置 → 密钥中保存）";
        }
        if (cfg.siteTokenRef() == null || cfg.siteTokenRef().isBlank()) {
            return "未配置站点令牌引用（siteTokenRef）";
        }
        if (!secrets.exists(cfg.siteTokenRef())) {
            return "站点令牌引用不存在：" + cfg.siteTokenRef() + "（请先在系统设置 → 密钥中保存）";
        }
        try {
            TunnelConfig.parseHostPort(cfg.localBind(), "localBind");
            TunnelConfig.parseHostPort(cfg.remoteForward(), "remoteForward");
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
        return client.notReadyReason();
    }

    private void connect(Session s) {
        TunnelConfig cfg = s.config;
        update(s, TunnelState.CONNECTING, "正在连接 " + cfg.sshHost() + ":" + cfg.sshPort());
        try {
            String key = secrets.resolve(cfg.keyRef()).orElseThrow(() -> new TunnelException("SSH 私钥引用不存在：" + cfg.keyRef()));
            s.forward = forwarder.open(cfg, key, settings.connectTimeout());
            s.connectedAt = clock.millis();
            s.nextSyncAt = 0;
            if (s.everConnected) {
                s.reconnects++;
            }
            s.everConnected = true;
            log.info("隧道已建立：site={}，{}@{}:{}，本地 {} → 远端 {}", cfg.siteCode(), cfg.sshUser(), cfg.sshHost(), cfg.sshPort(),
                    s.forward.localAddress(), cfg.remoteForward());
        } catch (TunnelException e) {
            s.forward = null;
            s.failures++;
            s.nextRetryAt = clock.millis() + backoffMs(s.failures);
            log.warn("隧道建立失败：site={}，原因={}，{} 秒后重试", cfg.siteCode(), e.getMessage(), backoffMs(s.failures) / 1000);
            update(s, TunnelState.DOWN, e.getMessage());
        }
    }

    private void sync(Session s) {
        TunnelConfig cfg = s.config;
        String siteToken = secrets.resolve(cfg.siteTokenRef()).orElse(null);
        if (siteToken == null) {
            update(s, TunnelState.CONFIG_ERROR, "站点令牌引用不存在：" + cfg.siteTokenRef());
            return;
        }
        InetSocketAddress addr = s.forward.localAddress();
        int rounds = 0;
        int accepted = 0;
        int duplicate = 0;
        int rejected = 0;
        try {
            EdgeSyncResponse resp;
            do {
                long t0 = clock.millis();
                Map<String, Object> request = buildRequest(cfg.siteId(), t0);
                resp = client.sync(addr, siteToken, request, settings.requestTimeout());
                long t1 = clock.millis();
                s.lastSyncAt = t1;
                for (ResultPayload r : resp.results()) {
                    IngestOutcome outcome = ingestor.ingest(cfg.siteId(), r, t1);
                    switch (outcome.status()) {
                        case IngestOutcome.ACCEPTED -> accepted++;
                        case IngestOutcome.DUPLICATE -> duplicate++;
                        default -> rejected++;
                    }
                }
                recordHeartbeat(s, resp, t0, t1);
                rounds++;
            } while (resp.more() && rounds < settings.maxDrainRounds());
            s.syncFailures = 0;
            s.failures = 0;
            s.lastSuccessAt = clock.millis();
            s.lastAccepted = accepted;
            s.lastDuplicate = duplicate;
            s.lastRejected = rejected;
            s.nextSyncAt = clock.millis() + (resp.more() ? 0 : settings.syncIntervalMs());
            if (rejected > 0) {
                log.warn("隧道同步结果部分被拒绝：site={}，accepted={}，duplicate={}，rejected={}", cfg.siteCode(), accepted, duplicate, rejected);
            }
            String message = "最近同步 " + rounds + " 次，入库 " + accepted + " 条";
            if (s.clockSkewWarning) {
                message += "；采集器时钟偏差 " + s.clockSkewMs + " ms，超过 " + settings.clockSkewWarnMs() + " ms，请检查 chronyd";
            }
            update(s, TunnelState.HEALTHY, message);
        } catch (TunnelException | RuntimeException e) {
            s.syncFailures++;
            s.nextSyncAt = clock.millis() + settings.syncIntervalMs();
            String reason = e instanceof TunnelException ? e.getMessage() : "同步处理异常：" + e.getClass().getSimpleName();
            if (s.syncFailures >= cfg.keepaliveCountMax()) {
                s.closeForward();
                s.failures++;
                s.nextRetryAt = clock.millis() + backoffMs(s.failures);
                log.warn("隧道同步连续失败 {} 次，断开重连：site={}，原因={}", s.syncFailures, cfg.siteCode(), reason);
                update(s, TunnelState.DOWN, "同步连续失败 " + s.syncFailures + " 次，已断开重连：" + reason);
                s.syncFailures = 0;
            } else {
                log.warn("隧道同步失败：site={}，第 {} 次，原因={}", cfg.siteCode(), s.syncFailures, reason);
                update(s, TunnelState.DEGRADED, "同步失败（第 " + s.syncFailures + " 次）：" + reason);
            }
        }
    }

    private Map<String, Object> buildRequest(String siteId, long now) {
        SiteDispatch dispatch = dispatcher.dispatch(siteId, Instant.ofEpochMilli(now));
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("slot", dispatch.slot().name());
        policy.put("nextSwitchAt", dispatch.nextSwitchAt().toEpochMilli());
        policy.put("tradingDay", dispatch.tradingDay());
        policy.put("slotParams", dispatch.params());
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("policyVersion", dispatch.policyVersion());
        request.put("policy", policy);
        request.put("jobs", dispatch.jobs());
        request.put("serverTime", now);
        return request;
    }

    private void recordHeartbeat(Session s, EdgeSyncResponse resp, long t0, long t1) {
        TunnelConfig cfg = s.config;
        if (s.collectorId == null) {
            s.collectorId = collectors.ensureTunnelCollector(cfg.siteId(), "tunnel-" + cfg.siteCode());
        }
        Long skew = null;
        if (resp.serverTime() != null && resp.serverTime() > 0) {
            skew = resp.serverTime() - (t0 + t1) / 2;
        } else if (resp.clockSkewHint() != null) {
            skew = resp.clockSkewHint();
        }
        s.clockSkewMs = skew;
        s.clockSkewWarning = skew != null && Math.abs(skew) > settings.clockSkewWarnMs();
        if (s.clockSkewWarning) {
            log.warn("采集器时钟偏差过大：site={}，偏差 {} ms", cfg.siteCode(), skew);
        }
        int queueCount = resp.queue() == null || resp.queue().count() == null ? 0 : resp.queue().count();
        long queueBytes = resp.queue() == null || resp.queue().bytes() == null ? 0 : resp.queue().bytes();
        s.queueCount = queueCount;
        s.queueBytes = queueBytes;
        s.collectorVersion = resp.version();
        boolean ok = collectors.heartbeat(s.collectorId, resp.version(), resp.slot(), queueCount, queueBytes, skew,
                "ssh:" + cfg.sshHost(), t1);
        if (!ok) {
            // 记录被吊销或删除：下次重新登记
            s.collectorId = null;
        }
    }

    long backoffMs(int failures) {
        int n = Math.max(1, failures);
        long delay = 2_000L << Math.min(n - 1, 10);
        return Math.min(delay, settings.maxBackoffMs());
    }

    private void update(Session s, TunnelState state, String message) {
        TunnelConfig cfg = s.config;
        long now = clock.millis();
        TunnelState previous = s.state;
        s.state = state;
        TunnelStatus status = new TunnelStatus(cfg.siteId(), state, state.label(), message, s.forward == null ? null : s.connectedAt,
                s.lastSyncAt, s.lastSuccessAt, Math.max(s.failures, s.syncFailures), s.reconnects,
                s.forward == null && (state == TunnelState.DOWN) ? s.nextRetryAt : null, s.clockSkewMs, s.clockSkewWarning,
                s.queueCount, s.queueBytes, s.collectorId, s.collectorVersion,
                s.forward == null ? null : s.forward.localAddress().getHostString() + ":" + s.forward.localAddress().getPort(),
                s.lastAccepted, s.lastDuplicate, s.lastRejected, now);
        statuses.put(cfg.siteId(), status);
        if (previous != state) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("state", state.name());
            payload.put("stateLabel", state.label());
            payload.put("previousState", previous == null ? null : previous.name());
            payload.put("message", message);
            payload.put("clockSkewMs", s.clockSkewMs);
            events.publish(Event.of(Topics.SITE_TUNNEL, cfg.siteId(), now, payload));
        }
    }

    @Override
    public synchronized void close() {
        for (Session s : sessions.values()) {
            s.closeForward();
        }
        sessions.clear();
        forwarder.close();
    }

    /** 单个隧道的运行时状态（仅在 tick 线程内修改）。 */
    private static final class Session {
        TunnelConfig config;
        SshForwarder.Forward forward;
        TunnelState state;
        int failures;
        int syncFailures;
        int reconnects;
        boolean everConnected;
        long nextRetryAt;
        long nextSyncAt;
        Long connectedAt;
        Long lastSyncAt;
        Long lastSuccessAt;
        Long clockSkewMs;
        boolean clockSkewWarning;
        Integer queueCount;
        Long queueBytes;
        String collectorId;
        String collectorVersion;
        int lastAccepted;
        int lastDuplicate;
        int lastRejected;

        Session(TunnelConfig config) {
            this.config = config;
        }

        void reset(TunnelConfig cfg) {
            this.config = cfg;
            this.failures = 0;
            this.syncFailures = 0;
            this.nextRetryAt = 0;
            this.nextSyncAt = 0;
            this.state = null;
        }

        void closeForward() {
            if (forward != null) {
                try {
                    forward.close();
                } catch (RuntimeException ignored) {
                    // 忽略
                }
                forward = null;
                connectedAt = null;
            }
        }
    }
}
