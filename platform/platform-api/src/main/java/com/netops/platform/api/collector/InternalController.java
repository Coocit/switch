package com.netops.platform.api.collector;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.netops.platform.api.common.ApiResponse;
import com.netops.platform.api.common.ClientIp;
import com.netops.platform.core.collector.CollectorInfo;
import com.netops.platform.core.collector.CollectorService;
import com.netops.platform.core.collector.IngestOutcome;
import com.netops.platform.core.collector.JobDispatcher;
import com.netops.platform.core.collector.ResultIngestor;
import com.netops.platform.core.collector.ResultPayload;
import com.netops.platform.core.collector.SiteDispatch;
import com.netops.platform.core.common.ApiException;
import com.netops.platform.core.common.ErrorCodes;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/**
 * 内部采集接口（边缘 ↔ 中心，{@code /internal/v1}，见 06 接口设计 4 节）。
 *
 * <ul>
 *   <li>{@code POST /register}：采集器携站点编码 + 一次性注册令牌注册，换取长期令牌（明文只返回一次）；</li>
 *   <li>{@code POST /heartbeat}：心跳，返回当前档位、策略版本、策略参数与本站点全部作业（job/v0）；</li>
 *   <li>{@code POST /results}：批量上报 result/v0 结果，逐条返回 accepted / duplicate / rejected；</li>
 *   <li>{@code POST /sync}：一次请求完成心跳 + 结果上报 + 取作业（隧道站点使用）；</li>
 *   <li>{@code GET|POST /ping}：连通性探测。</li>
 * </ul>
 * 除注册与 ping 外，请求必须携带 {@code X-Collector-Id} 与 {@code X-Collector-Token} 头；
 * 结果归属站点以长期令牌绑定的站点为准，不信任请求体中的 siteId。
 */
@RestController
@RequestMapping("/internal/v1")
public class InternalController {

    private static final Logger log = LoggerFactory.getLogger(InternalController.class);
    public static final String HEADER_COLLECTOR_ID = "X-Collector-Id";
    public static final String HEADER_COLLECTOR_TOKEN = "X-Collector-Token";
    private static final int MAX_RESULTS_PER_BATCH = 1000;
    private static final int DIRECT_HEARTBEAT_INTERVAL_SEC = 30;

    private final CollectorService collectors;
    private final ResultIngestor ingestor;
    private final JobDispatcher dispatcher;
    private final ObjectMapper mapper;
    private final Clock clock;

    public InternalController(CollectorService collectors, ResultIngestor ingestor, JobDispatcher dispatcher,
                              ObjectMapper mapper, Clock clock) {
        this.collectors = collectors;
        this.ingestor = ingestor;
        this.dispatcher = dispatcher;
        this.mapper = mapper;
        this.clock = clock;
    }

    public record RegisterRequest(String siteCode, String enrollToken, String role, String name, String version,
                                  String arch, Object capabilities) {
    }

    public record QueueInfo(Integer count, Long bytes) {
    }

    public record HeartbeatRequest(String collectorId, String siteId, String version, String slot, QueueInfo queue,
                                   Long lastCollectedAt, Long clockSkewHint, Long clientTimeMs) {
    }

    public record ResultsRequest(List<ResultPayload> results) {
    }

    public record SyncRequest(HeartbeatRequest heartbeat, List<ResultPayload> results) {
    }

    @RequestMapping(value = "/ping", method = {RequestMethod.GET, RequestMethod.POST})
    public ApiResponse<Map<String, Object>> ping() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("ok", true);
        data.put("protocol", "internal/v1");
        data.put("serverTime", clock.millis());
        return ApiResponse.ok(data);
    }

    @PostMapping("/register")
    public ApiResponse<Map<String, Object>> register(@RequestBody(required = false) RegisterRequest request,
                                                     jakarta.servlet.http.HttpServletRequest http) {
        if (request == null) {
            throw ApiException.validation("请求体不能为空");
        }
        String capabilities = null;
        if (request.capabilities() != null) {
            if (request.capabilities() instanceof String s) {
                capabilities = s;
            } else {
                try {
                    capabilities = mapper.writeValueAsString(request.capabilities());
                } catch (JsonProcessingException e) {
                    throw ApiException.validation("capabilities 无法序列化");
                }
            }
        }
        CollectorService.RegisterResult result = collectors.register(request.siteCode(), request.enrollToken(),
                request.role(), request.name(), request.version(), request.arch(), capabilities, ClientIp.of(http));
        log.info("采集器注册成功：collectorId={}，siteId={}，role={}，version={}",
                result.collectorId(), result.siteId(), request.role(), request.version());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("siteId", result.siteId());
        data.put("collectorId", result.collectorId());
        data.put("collectorToken", result.collectorToken());
        data.put("heartbeatIntervalSec", DIRECT_HEARTBEAT_INTERVAL_SEC);
        return ApiResponse.ok(data);
    }

    @PostMapping("/heartbeat")
    public ApiResponse<Map<String, Object>> heartbeat(@RequestHeader(value = HEADER_COLLECTOR_ID, required = false) String collectorId,
                                                      @RequestHeader(value = HEADER_COLLECTOR_TOKEN, required = false) String collectorToken,
                                                      @RequestBody(required = false) HeartbeatRequest request,
                                                      jakarta.servlet.http.HttpServletRequest http) {
        CollectorInfo collector = requireCollector(collectorId, collectorToken);
        HeartbeatRequest hb = request == null ? emptyHeartbeat() : request;
        if (hb.collectorId() != null && !hb.collectorId().isBlank() && !hb.collectorId().trim().equals(collector.id())) {
            throw ApiException.validation("collectorId 与认证头不一致");
        }
        return ApiResponse.ok(doHeartbeat(collector, hb, http));
    }

    @PostMapping("/results")
    public ApiResponse<Map<String, Object>> results(@RequestHeader(value = HEADER_COLLECTOR_ID, required = false) String collectorId,
                                                    @RequestHeader(value = HEADER_COLLECTOR_TOKEN, required = false) String collectorToken,
                                                    @RequestBody(required = false) ResultsRequest request) {
        CollectorInfo collector = requireCollector(collectorId, collectorToken);
        if (request == null || request.results() == null) {
            throw ApiException.validation("缺少 results");
        }
        return ApiResponse.ok(doResults(collector, request.results()));
    }

    @PostMapping("/sync")
    public ApiResponse<Map<String, Object>> sync(@RequestHeader(value = HEADER_COLLECTOR_ID, required = false) String collectorId,
                                                 @RequestHeader(value = HEADER_COLLECTOR_TOKEN, required = false) String collectorToken,
                                                 @RequestBody(required = false) SyncRequest request,
                                                 jakarta.servlet.http.HttpServletRequest http) {
        CollectorInfo collector = requireCollector(collectorId, collectorToken);
        if (request == null) {
            throw ApiException.validation("请求体不能为空");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("ok", true);
        data.put("heartbeat", doHeartbeat(collector, request.heartbeat() == null ? emptyHeartbeat() : request.heartbeat(), http));
        if (request.results() != null) {
            data.put("results", doResults(collector, request.results()));
        } else {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("accepted", 0);
            empty.put("duplicate", 0);
            empty.put("rejected", 0);
            empty.put("results", List.of());
            data.put("results", empty);
        }
        return ApiResponse.ok(data);
    }

    // ------------------------------------------------------------------
    // 内部方法
    // ------------------------------------------------------------------

    private CollectorInfo requireCollector(String collectorId, String collectorToken) {
        return collectors.authenticate(collectorId, collectorToken)
                .orElseThrow(() -> new ApiException(ErrorCodes.UNAUTHENTICATED, 401, "采集器认证失败"));
    }

    private Map<String, Object> doHeartbeat(CollectorInfo collector, HeartbeatRequest hb, jakarta.servlet.http.HttpServletRequest http) {
        long now = clock.millis();
        Long skew = hb.clockSkewHint();
        if (skew == null && hb.clientTimeMs() != null) {
            skew = hb.clientTimeMs() - now;
        }
        int queueCount = hb.queue() == null || hb.queue().count() == null ? 0 : Math.max(0, hb.queue().count());
        long queueBytes = hb.queue() == null || hb.queue().bytes() == null ? 0 : Math.max(0L, hb.queue().bytes());
        boolean updated = collectors.heartbeat(collector.id(), hb.version(), hb.slot(), queueCount, queueBytes, skew,
                ClientIp.of(http), now);
        if (!updated) {
            throw new ApiException(ErrorCodes.TOKEN_INVALID, 401, "采集器已吊销或不存在");
        }
        SiteDispatch dispatch = dispatcher.dispatch(collector.siteId(), Instant.ofEpochMilli(now));
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("slot", dispatch.slot().name());
        policy.put("nextSwitchAt", dispatch.nextSwitchAt().toEpochMilli());
        policy.put("tradingDay", dispatch.tradingDay());
        policy.put("slotParams", dispatch.params());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("ok", true);
        data.put("serverTime", now);
        data.put("pendingJobs", dispatch.jobs().size());
        data.put("policyVersion", dispatch.policyVersion());
        data.put("policy", policy);
        data.put("jobs", dispatch.jobs());
        return data;
    }

    private Map<String, Object> doResults(CollectorInfo collector, List<ResultPayload> results) {
        if (results.size() > MAX_RESULTS_PER_BATCH) {
            throw ApiException.validation("单次上报结果不能超过 " + MAX_RESULTS_PER_BATCH + " 条");
        }
        long now = clock.millis();
        int accepted = 0;
        int duplicate = 0;
        int rejected = 0;
        List<IngestOutcome> outcomes = new ArrayList<>(results.size());
        for (ResultPayload payload : results) {
            IngestOutcome outcome = ingestor.ingest(collector.siteId(), payload, now);
            outcomes.add(outcome);
            switch (outcome.status()) {
                case IngestOutcome.ACCEPTED -> accepted++;
                case IngestOutcome.DUPLICATE -> duplicate++;
                default -> rejected++;
            }
        }
        if (rejected > 0) {
            log.warn("采集结果部分被拒绝：collectorId={}，siteId={}，rejected={}，accepted={}，duplicate={}",
                    collector.id(), collector.siteId(), rejected, accepted, duplicate);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("accepted", accepted);
        data.put("duplicate", duplicate);
        data.put("rejected", rejected);
        data.put("results", outcomes);
        return data;
    }

    private static HeartbeatRequest emptyHeartbeat() {
        return new HeartbeatRequest(null, null, null, null, null, null, null, null);
    }
}
