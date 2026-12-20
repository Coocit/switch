package com.netops.platform.api.health;

import com.netops.platform.api.common.ApiResponse;
import com.netops.platform.core.collector.CollectorService;
import com.netops.platform.core.monitor.MonitorService;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 健康检查（无需认证）：只返回版本与状态摘要，不暴露任何敏感配置。
 * 响应示例见 06 接口设计 2.5 节。
 */
@RestController
public class HealthController {

    private final JdbcTemplate jdbc;
    private final CollectorService collectors;
    private final MonitorService monitor;
    private final Clock clock;
    private final String version;

    public HealthController(JdbcTemplate jdbc, CollectorService collectors, MonitorService monitor, Clock clock,
                            @Value("${netops.version:0.1.0}") String version) {
        this.jdbc = jdbc;
        this.collectors = collectors;
        this.monitor = monitor;
        this.clock = clock;
        this.version = version;
    }

    @GetMapping("/api/v1/health")
    public ApiResponse<Map<String, Object>> health() {
        long now = clock.millis();
        String db = "up";
        long online = 0;
        long total = 0;
        Map<String, String> slots = Map.of();
        try {
            jdbc.queryForObject("SELECT 1", Integer.class);
            online = collectors.countByStatus("online");
            Long n = jdbc.queryForObject("SELECT COUNT(*) FROM collector WHERE revoked_at IS NULL", Long.class);
            total = n == null ? 0 : n;
            slots = monitor.activeSlots(now);
        } catch (RuntimeException e) {
            db = "down";
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("version", version);
        data.put("db", db);
        data.put("collectorsOnline", online);
        data.put("collectorsTotal", total);
        data.put("activeSlots", slots);
        data.put("serverTime", now);
        return ApiResponse.ok(data);
    }
}
