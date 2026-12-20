package com.netops.platform.api.tool;

import com.netops.platform.api.common.ApiResponse;
import com.netops.platform.api.common.ClientIp;
import com.netops.platform.api.common.TraceContext;
import com.netops.platform.api.common.Validate;
import com.netops.platform.api.security.AuthContext;
import com.netops.platform.api.security.AuthPrincipal;
import com.netops.platform.api.security.Permissions;
import com.netops.platform.core.audit.AuditService;
import com.netops.platform.core.common.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 网络工具：Ping 与 TCP 端口探测（需 tools:use 权限）。
 *
 * <p>M0 仅支持 {@code executor = center}（由中心直接执行，不经过 shell，目标地址只允许主机名/IP 字符）；
 * 指定站点执行随采集器任务通道在后续里程碑提供。交易时段不提供带宽/网速测试类工具。
 */
@RestController
@RequestMapping("/api/v1/tools")
public class ToolController {

    private static final Pattern TARGET = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:-]{0,251}$");

    private final AuditService audit;

    public ToolController(AuditService audit) {
        this.audit = audit;
    }

    public record PingRequest(String target, Integer count, Integer timeoutMs, String executor) {
    }

    public record PingResult(String target, String resolvedIp, int sent, int received, double lossPercent,
                             Double rttMinMs, Double rttAvgMs, Double rttMaxMs, boolean reachable, String executor,
                             long durationMs) {
    }

    public record PortCheckRequest(String target, Integer port, Integer timeoutMs, String executor) {
    }

    public record PortCheckResult(String target, int port, boolean open, Long latencyMs, String error, String executor) {
    }

    @PostMapping("/ping")
    public ApiResponse<PingResult> ping(@RequestBody(required = false) PingRequest request, HttpServletRequest http) {
        AuthPrincipal principal = AuthContext.requirePermission(Permissions.TOOLS_USE);
        if (request == null) {
            throw ApiException.validation("请求体不能为空");
        }
        String target = validateTarget(request.target());
        requireCenterExecutor(request.executor());
        int count = Validate.intRange(request.count(), "count", 1, 10, 4);
        int timeoutMs = Validate.intRange(request.timeoutMs(), "timeoutMs", 100, 10_000, 1000);
        InetAddress address = resolve(target);
        long start = System.nanoTime();
        int received = 0;
        double min = Double.MAX_VALUE;
        double max = 0;
        double sum = 0;
        for (int i = 0; i < count; i++) {
            long t0 = System.nanoTime();
            boolean ok;
            try {
                ok = address.isReachable(timeoutMs);
            } catch (IOException e) {
                ok = false;
            }
            if (ok) {
                long elapsedNanos = System.nanoTime() - t0;
                received++;
                double ms = elapsedNanos / 1_000_000.0;
                min = Math.min(min, ms);
                max = Math.max(max, ms);
                sum += ms;
            }
        }
        long durationMs = (System.nanoTime() - start) / 1_000_000L;
        Double rttMin = received > 0 ? round3(min) : null;
        Double rttAvg = received > 0 ? round3(sum / received) : null;
        Double rttMax = received > 0 ? round3(max) : null;
        double loss = count == 0 ? 100.0 : (count - received) * 100.0 / count;
        boolean reachable = received > 0;
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("target", target);
        snapshot.put("reachable", reachable);
        snapshot.put("sent", count);
        snapshot.put("received", received);
        audit.record(null, principal.actorId(), "tools.ping", "tool", target, null, snapshot,
                ClientIp.of(http), TraceContext.traceId());
        return ApiResponse.ok(new PingResult(target, address.getHostAddress(), count, received, round3(loss),
                rttMin, rttAvg, rttMax, reachable, "center", durationMs));
    }

    @PostMapping("/port-check")
    public ApiResponse<PortCheckResult> portCheck(@RequestBody(required = false) PortCheckRequest request,
                                                  HttpServletRequest http) {
        AuthPrincipal principal = AuthContext.requirePermission(Permissions.TOOLS_USE);
        if (request == null) {
            throw ApiException.validation("请求体不能为空");
        }
        String target = validateTarget(request.target());
        if (request.port() == null) {
            throw ApiException.validation("port 不能为空");
        }
        int port = Validate.intRange(request.port(), "port", 1, 65535, 0);
        int timeoutMs = Validate.intRange(request.timeoutMs(), "timeoutMs", 100, 10_000, 2000);
        requireCenterExecutor(request.executor());
        InetAddress address = resolve(target);
        boolean open;
        Long latencyMs = null;
        String error = null;
        long t0 = System.nanoTime();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(address, port), timeoutMs);
            latencyMs = (System.nanoTime() - t0) / 1_000_000L;
            open = true;
        } catch (IOException e) {
            open = false;
            error = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : "：" + e.getMessage());
        }
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("target", target);
        snapshot.put("port", port);
        snapshot.put("open", open);
        audit.record(null, principal.actorId(), "tools.port-check", "tool", target + ":" + port, null, snapshot,
                ClientIp.of(http), TraceContext.traceId());
        return ApiResponse.ok(new PortCheckResult(target, port, open, latencyMs, error, "center"));
    }

    private static String validateTarget(String value) {
        String target = Validate.text(value, "target", 253);
        if (!TARGET.matcher(target).matches()) {
            throw ApiException.validation("target 不是合法的主机名或 IP 地址：" + target);
        }
        return target;
    }

    private static void requireCenterExecutor(String executor) {
        String ex = executor == null || executor.isBlank() ? "center" : executor.trim();
        if (!"center".equals(ex)) {
            throw ApiException.validation("M0 仅支持 executor=center（站点侧执行将在后续里程碑提供）");
        }
    }

    private static InetAddress resolve(String target) {
        try {
            return InetAddress.getByName(target);
        } catch (UnknownHostException e) {
            throw ApiException.validation("无法解析目标地址：" + target);
        }
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
