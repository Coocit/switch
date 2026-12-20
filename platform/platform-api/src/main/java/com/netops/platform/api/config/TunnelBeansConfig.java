package com.netops.platform.api.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.netops.platform.core.collector.CollectorService;
import com.netops.platform.core.collector.JobDispatcher;
import com.netops.platform.core.collector.ResultIngestor;
import com.netops.platform.core.event.EventBus;
import com.netops.platform.core.security.SecretStore;
import com.netops.platform.core.tunnel.EdgeSyncClient;
import com.netops.platform.core.tunnel.HttpsEdgeSyncClient;
import com.netops.platform.core.tunnel.MinaSshForwarder;
import com.netops.platform.core.tunnel.SshForwarder;
import com.netops.platform.core.tunnel.TunnelManager;
import com.netops.platform.core.tunnel.TunnelRepository;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 隧道管理器装配（见 13 部署手册 §4.5）。
 *
 * <p>TLS 信任默认取 {@code netops.tunnel.ca-file}（采集器证书的 CA，PEM）；未配置且未显式开启
 * {@code netops.tunnel.insecure-skip-verify} 时，隧道站点保持“配置错误”状态且不尝试建链。
 * {@code insecure-skip-verify} 仅用于开发联调，生产环境禁止开启。
 */
@Configuration
public class TunnelBeansConfig {

    private static final Logger log = LoggerFactory.getLogger(TunnelBeansConfig.class);

    @Bean
    public SshForwarder sshForwarder() {
        return new MinaSshForwarder();
    }

    @Bean
    public EdgeSyncClient edgeSyncClient(ObjectMapper mapper,
                                         @Value("${netops.tunnel.ca-file:}") String caFile,
                                         @Value("${netops.tunnel.insecure-skip-verify:false}") boolean insecureSkipVerify,
                                         @Value("${netops.tunnel.connect-timeout-ms:10000}") long connectTimeoutMs) {
        Path ca = caFile == null || caFile.isBlank() ? null : Path.of(caFile.trim());
        if (insecureSkipVerify) {
            log.warn("已开启 netops.tunnel.insecure-skip-verify：隧道同步不校验采集器证书，仅限开发联调使用");
        }
        if (ca == null && !insecureSkipVerify) {
            log.warn("未配置 netops.tunnel.ca-file：ssh_tunnel 站点不会建立隧道（配置错误状态）");
        }
        return new HttpsEdgeSyncClient(mapper, ca, insecureSkipVerify, Duration.ofMillis(Math.max(500L, connectTimeoutMs)));
    }

    @Bean(destroyMethod = "close")
    public TunnelManager tunnelManager(TunnelRepository repository, SecretStore secrets, SshForwarder forwarder,
                                       EdgeSyncClient client, JobDispatcher dispatcher, ResultIngestor ingestor,
                                       CollectorService collectors, EventBus events, Clock clock,
                                       @Value("${netops.tunnel.sync-interval-ms:15000}") long syncIntervalMs,
                                       @Value("${netops.tunnel.connect-timeout-ms:10000}") long connectTimeoutMs,
                                       @Value("${netops.tunnel.request-timeout-ms:15000}") long requestTimeoutMs,
                                       @Value("${netops.tunnel.max-drain-rounds:20}") int maxDrainRounds,
                                       @Value("${netops.tunnel.clock-skew-warn-ms:2000}") long clockSkewWarnMs,
                                       @Value("${netops.tunnel.max-backoff-ms:60000}") long maxBackoffMs) {
        TunnelManager.Settings settings = new TunnelManager.Settings(Math.max(1000L, syncIntervalMs),
                Duration.ofMillis(Math.max(500L, connectTimeoutMs)), Duration.ofMillis(Math.max(500L, requestTimeoutMs)),
                Math.max(1, maxDrainRounds), Math.max(1L, clockSkewWarnMs), Math.max(1000L, maxBackoffMs));
        return new TunnelManager(repository, secrets, forwarder, client, dispatcher, ingestor, collectors, events, clock, settings);
    }
}
