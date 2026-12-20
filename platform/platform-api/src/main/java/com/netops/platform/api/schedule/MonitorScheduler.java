package com.netops.platform.api.schedule;

import com.netops.platform.core.collector.CollectorService;
import com.netops.platform.core.monitor.MonitorService;
import com.netops.platform.core.tunnel.TunnelManager;
import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 周期调度（默认每 5 秒）：站点档位切换检测与事件推送、设备离线判定与告警、已恢复告警归档、采集器心跳超时离线、隧道对账与同步。
 * 各步骤相互隔离，单步失败只记录日志，不影响其它步骤与下一次调度。
 */
@Component
@ConditionalOnProperty(name = "netops.scheduler.enabled", havingValue = "true", matchIfMissing = true)
public class MonitorScheduler {

    private static final Logger log = LoggerFactory.getLogger(MonitorScheduler.class);

    private final MonitorService monitor;
    private final CollectorService collectors;
    private final TunnelManager tunnels;
    private final Clock clock;
    private final long collectorStaleMs;

    public MonitorScheduler(MonitorService monitor, CollectorService collectors, TunnelManager tunnels, Clock clock,
                            @Value("${netops.collector.stale-ms:90000}") long collectorStaleMs) {
        this.monitor = monitor;
        this.collectors = collectors;
        this.tunnels = tunnels;
        this.clock = clock;
        this.collectorStaleMs = Math.max(1000L, collectorStaleMs);
    }

    @Scheduled(fixedDelayString = "${netops.scheduler.tick-ms:5000}",
            initialDelayString = "${netops.scheduler.initial-delay-ms:5000}")
    public void tick() {
        long now = clock.millis();
        try {
            monitor.detectSlotChanges(now);
        } catch (RuntimeException e) {
            log.error("站点档位切换检测失败：{}", e.toString());
        }
        try {
            int offline = monitor.detectOffline(now);
            if (offline > 0) {
                log.info("离线判定：{} 台设备进入离线状态", offline);
            }
        } catch (RuntimeException e) {
            log.error("设备离线检测失败：{}", e.toString());
        }
        try {
            int archived = monitor.archiveRecoveredAlarms(now);
            if (archived > 0) {
                log.info("已归档 {} 条超期的已恢复告警", archived);
            }
        } catch (RuntimeException e) {
            log.error("告警归档失败：{}", e.toString());
        }
        try {
            int stale = collectors.markStaleOffline(now, collectorStaleMs);
            if (stale > 0) {
                log.warn("{} 个采集器心跳超时，已标记为离线", stale);
            }
        } catch (RuntimeException e) {
            log.error("采集器超时离线检测失败：{}", e.toString());
        }
        try {
            tunnels.tick();
        } catch (RuntimeException e) {
            log.error("隧道管理器调度失败：{}", e.toString());
        }
    }
}
