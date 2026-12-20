package com.netops.platform.api.site;

import com.netops.platform.api.common.ApiResponse;
import com.netops.platform.api.common.ClientIp;
import com.netops.platform.api.common.TraceContext;
import com.netops.platform.api.common.Validate;
import com.netops.platform.api.security.AuthContext;
import com.netops.platform.api.security.AuthPrincipal;
import com.netops.platform.api.security.Permissions;
import com.netops.platform.core.audit.AuditService;
import com.netops.platform.core.collector.CollectorService;
import com.netops.platform.core.collector.JobDispatcher;
import com.netops.platform.core.common.ApiException;
import com.netops.platform.core.common.Ids;
import com.netops.platform.core.common.PageResult;
import com.netops.platform.core.schedule.PolicyRepository;
import com.netops.platform.core.schedule.SlotDecision;
import com.netops.platform.core.schedule.SlotPolicyService;
import com.netops.platform.core.schedule.TimeSlot;
import com.netops.platform.core.schedule.TradeCalendar;
import com.netops.platform.core.security.SecretStore;
import com.netops.platform.core.tunnel.TunnelManager;
import com.netops.platform.core.tunnel.TunnelStatus;
import jakarta.servlet.http.HttpServletRequest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 站点管理：列表 / 新建 / 详情 / 修改 / 软删除、站点当前档位与通道状态、一次性采集器注册令牌。
 * 站点是数据范围的最小单位：非系统管理员只能看到并操作被授权的站点，越权返回 403 NOP-2103。
 */
@RestController
@RequestMapping("/api/v1/sites")
public class SiteController {

    private static final Pattern CODE_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_-]{1,31}$");
    private static final Set<String> ACCESS_MODES = Set.of("direct", "ssh_tunnel", "ssh_exec");
    private static final Set<String> STATUSES = Set.of("enabled", "disabled");
    private static final Set<String> DIRECTIONS = Set.of("center_dials", "edge_reverse");
    private static final String SITE_COLS = "id, code, name, timezone, access_mode, calendar_code, policy_id, status, created_at, updated_at";
    private static final String TUNNEL_COLS = "id, site_id, direction, ssh_host, ssh_port, ssh_user, key_ref, host_key_fingerprint, "
            + "local_bind, remote_forward, keepalive_interval_sec, keepalive_count_max, enabled, site_token_ref";

    private final JdbcTemplate jdbc;
    private final AuditService audit;
    private final CollectorService collectors;
    private final JobDispatcher dispatcher;
    private final PolicyRepository policies;
    private final SlotPolicyService slotPolicy;
    private final TradeCalendar calendar;
    private final Clock clock;
    private final TunnelManager tunnels;

    public SiteController(JdbcTemplate jdbc, AuditService audit, CollectorService collectors, JobDispatcher dispatcher,
                          PolicyRepository policies, SlotPolicyService slotPolicy, TradeCalendar calendar, Clock clock,
                          TunnelManager tunnels) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.collectors = collectors;
        this.dispatcher = dispatcher;
        this.policies = policies;
        this.slotPolicy = slotPolicy;
        this.calendar = calendar;
        this.clock = clock;
        this.tunnels = tunnels;
    }

    // ------------------------------------------------------------------
    // 视图与请求体
    // ------------------------------------------------------------------

    public record TunnelView(String id, String direction, String sshHost, int sshPort, String sshUser, String keyRef,
                             String hostKeyFingerprint, String localBind, String remoteForward,
                             int keepaliveIntervalSec, int keepaliveCountMax, boolean enabled, String siteTokenRef) {
    }

    public record SiteView(String id, String code, String name, String timezone, String accessMode, String calendarCode,
                           String policyId, String status, TunnelView tunnel, long createdAt, Long updatedAt) {
    }

    public record TunnelRequest(String direction, String sshHost, Integer sshPort, String sshUser, String keyRef,
                                String hostKeyFingerprint, String localBind, String remoteForward,
                                Integer keepaliveIntervalSec, Integer keepaliveCountMax, Boolean enabled,
                                String siteTokenRef) {
    }

    public record CreateSiteRequest(String code, String name, String timezone, String accessMode, String calendarCode,
                                    String policyId, String status, TunnelRequest tunnel) {
    }

    public record UpdateSiteRequest(String name, String timezone, String accessMode, String calendarCode,
                                    String policyId, String status, TunnelRequest tunnel) {
    }

    public record CollectorStats(int total, int online, Long lastHeartbeatAt, String status) {
    }

    public record DeviceStats(int total, int online, int offline) {
    }

    public record SiteStatusView(String siteId, String siteCode, String siteName, String accessMode, String slot,
                                 String slotLabel, boolean protectedSlot, long nextSwitchAt, boolean tradingDay,
                                 String policyId, String policyVersion, CollectorStats collectors, DeviceStats devices,
                                 TunnelView tunnel, TunnelStatus tunnelStatus, long serverTime) {
    }

    public record CollectorTokenRequest(Integer ttlSeconds) {
    }

    public record EnrollTokenView(String id, String siteId, String token, long expiresAt) {
    }

    // ------------------------------------------------------------------
    // 接口
    // ------------------------------------------------------------------

    @GetMapping
    public ApiResponse<PageResult<SiteView>> list(@RequestParam(required = false) String keyword,
                                                   @RequestParam(required = false) Integer page,
                                                   @RequestParam(required = false) Integer size) {
        AuthContext.require();
        List<String> allowed = AuthContext.siteFilter();
        int p = Validate.page(page);
        int s = Validate.size(size);
        if (allowed != null && allowed.isEmpty()) {
            return ApiResponse.ok(new PageResult<>(List.of(), 0, p, s));
        }
        StringBuilder where = new StringBuilder(" WHERE deleted_at IS NULL");
        List<Object> args = new ArrayList<>();
        if (allowed != null) {
            where.append(" AND id IN (").append(String.join(", ", java.util.Collections.nCopies(allowed.size(), "?"))).append(")");
            args.addAll(allowed);
        }
        if (keyword != null && !keyword.isBlank()) {
            String like = "%" + escapeLike(keyword.trim().toLowerCase()) + "%";
            where.append(" AND (lower(code) LIKE ? ESCAPE '\\' OR lower(name) LIKE ? ESCAPE '\\')");
            args.add(like);
            args.add(like);
        }
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM site" + where, Long.class, args.toArray());
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(s);
        pageArgs.add((long) (p - 1) * s);
        List<SiteRow> rows = jdbc.query("SELECT " + SITE_COLS + " FROM site" + where + " ORDER BY code LIMIT ? OFFSET ?",
                (rs, i) -> mapSite(rs), pageArgs.toArray());
        List<SiteView> items = new ArrayList<>(rows.size());
        for (SiteRow r : rows) {
            items.add(view(r));
        }
        return ApiResponse.ok(new PageResult<>(items, total == null ? 0 : total, p, s));
    }

    @PostMapping
    @Transactional
    public ApiResponse<SiteView> create(@RequestBody(required = false) CreateSiteRequest request, HttpServletRequest http) {
        AuthPrincipal principal = AuthContext.requirePermission(Permissions.SITE_MANAGE);
        if (request == null) {
            throw ApiException.validation("请求体不能为空");
        }
        String code = Validate.text(request.code(), "code", 32);
        if (!CODE_PATTERN.matcher(code).matches()) {
            throw ApiException.validation("code 只能包含字母、数字、下划线和连字符，长度 2–32，且以字母或数字开头");
        }
        String name = Validate.text(request.name(), "name", 100);
        String timezone = validateTimezone(request.timezone() == null || request.timezone().isBlank() ? "Asia/Shanghai" : request.timezone().trim());
        String accessMode = request.accessMode() == null || request.accessMode().isBlank() ? "direct" : Validate.oneOf(request.accessMode().trim(), "accessMode", ACCESS_MODES);
        String calendarCode = request.calendarCode() == null || request.calendarCode().isBlank() ? "CN-A" : Validate.text(request.calendarCode(), "calendarCode", 32);
        String policyId = request.policyId() == null || request.policyId().isBlank() ? "default" : Validate.text(request.policyId(), "policyId", 64);
        requirePolicyExists(policyId);
        String status = request.status() == null || request.status().isBlank() ? "enabled" : Validate.oneOf(request.status().trim(), "status", STATUSES);
        if (request.tunnel() != null && !"ssh_tunnel".equals(accessMode)) {
            throw ApiException.validation("仅 accessMode=ssh_tunnel 的站点可配置隧道");
        }
        Long dup = jdbc.queryForObject("SELECT COUNT(*) FROM site WHERE code = ?", Long.class, code);
        if (dup != null && dup > 0) {
            throw ApiException.conflict("站点编码已存在：" + code);
        }
        long now = clock.millis();
        String id = Ids.newId(Ids.SITE);
        TunnelRow tunnel = request.tunnel() == null ? null : validateTunnel(request.tunnel());
        jdbc.update("INSERT INTO site (id, code, name, timezone, access_mode, calendar_code, policy_id, status, created_at, created_by) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, code, name, timezone, accessMode, calendarCode, policyId, status, now, principal.actorId());
        if (tunnel != null) {
            insertTunnel(id, tunnel, now);
        }
        SiteView after = view(requireSite(id));
        audit.record(id, principal.actorId(), "site.create", "site", id, null, after,
                ClientIp.of(http), TraceContext.traceId());
        return ApiResponse.ok(after);
    }

    @GetMapping("/{id}")
    public ApiResponse<SiteView> get(@PathVariable String id) {
        AuthContext.require();
        return ApiResponse.ok(view(requireSite(id)));
    }

    @PutMapping("/{id}")
    @Transactional
    public ApiResponse<SiteView> update(@PathVariable String id, @RequestBody(required = false) UpdateSiteRequest request,
                                        HttpServletRequest http) {
        AuthPrincipal principal = AuthContext.requirePermission(Permissions.SITE_MANAGE);
        SiteRow before = requireSite(id);
        if (request == null) {
            throw ApiException.validation("请求体不能为空");
        }
        String name = request.name() == null ? before.name() : Validate.text(request.name(), "name", 100);
        String timezone = request.timezone() == null ? before.timezone() : validateTimezone(request.timezone().trim());
        String accessMode = request.accessMode() == null ? before.accessMode() : Validate.oneOf(request.accessMode().trim(), "accessMode", ACCESS_MODES);
        String calendarCode = request.calendarCode() == null ? before.calendarCode() : Validate.text(request.calendarCode(), "calendarCode", 32);
        String policyId = request.policyId() == null ? before.policyId() : Validate.text(request.policyId(), "policyId", 64);
        if (request.policyId() != null) {
            requirePolicyExists(policyId);
        }
        String status = request.status() == null ? before.status() : Validate.oneOf(request.status().trim(), "status", STATUSES);
        if (request.tunnel() != null && !"ssh_tunnel".equals(accessMode)) {
            throw ApiException.validation("仅 accessMode=ssh_tunnel 的站点可配置隧道");
        }
        long now = clock.millis();
        jdbc.update("UPDATE site SET name = ?, timezone = ?, access_mode = ?, calendar_code = ?, policy_id = ?, status = ?, "
                        + "updated_at = ?, updated_by = ? WHERE id = ?",
                name, timezone, accessMode, calendarCode, policyId, status, now, principal.actorId(), id);
        if (!"ssh_tunnel".equals(accessMode)) {
            jdbc.update("DELETE FROM site_tunnel WHERE site_id = ?", id);
        } else if (request.tunnel() != null) {
            TunnelRow tunnel = validateTunnel(request.tunnel());
            TunnelRow existing = loadTunnelRow(id);
            if (existing == null) {
                insertTunnel(id, tunnel, now);
            } else {
                jdbc.update("UPDATE site_tunnel SET direction = ?, ssh_host = ?, ssh_port = ?, ssh_user = ?, key_ref = ?, "
                                + "host_key_fingerprint = ?, local_bind = ?, remote_forward = ?, keepalive_interval_sec = ?, "
                                + "keepalive_count_max = ?, enabled = ?, site_token_ref = ?, updated_at = ? WHERE site_id = ?",
                        tunnel.direction, tunnel.sshHost, tunnel.sshPort, tunnel.sshUser, tunnel.keyRef, tunnel.hostKeyFingerprint,
                        tunnel.localBind, tunnel.remoteForward, tunnel.keepaliveIntervalSec, tunnel.keepaliveCountMax,
                        tunnel.enabled ? 1 : 0, tunnel.siteTokenRef, now, id);
            }
        }
        SiteView beforeView = view(before);
        SiteView afterView = view(requireSite(id));
        audit.record(id, principal.actorId(), "site.update", "site", id, beforeView, afterView,
                ClientIp.of(http), TraceContext.traceId());
        return ApiResponse.ok(afterView);
    }

    @DeleteMapping("/{id}")
    @Transactional
    public ApiResponse<Void> delete(@PathVariable String id, HttpServletRequest http) {
        AuthPrincipal principal = AuthContext.requirePermission(Permissions.SITE_MANAGE);
        SiteRow before = requireSite(id);
        Long devices = jdbc.queryForObject("SELECT COUNT(*) FROM device WHERE site_id = ? AND deleted_at IS NULL", Long.class, id);
        if (devices != null && devices > 0) {
            throw ApiException.conflict("站点下仍有 " + devices + " 台设备，无法删除");
        }
        long now = clock.millis();
        // 软删除并把编码改写为已删除后缀，释放唯一索引以允许以后重新使用同一站点编码
        jdbc.update("UPDATE site SET deleted_at = ?, updated_at = ?, updated_by = ?, code = ? WHERE id = ?",
                now, now, principal.actorId(), before.code() + "#deleted-" + id, id);
        audit.record(id, principal.actorId(), "site.delete", "site", id, view(before), null,
                ClientIp.of(http), TraceContext.traceId());
        return ApiResponse.ok(null);
    }

    @GetMapping("/{id}/status")
    public ApiResponse<SiteStatusView> status(@PathVariable String id) {
        AuthContext.requirePermission(Permissions.DEVICE_READ);
        SiteRow site = requireSite(id);
        PolicyRepository.PolicyRow policyRow = policies.loadRow(site.policyId());
        long now = clock.millis();
        SlotDecision decision = slotPolicy.decide(Instant.ofEpochMilli(now), zoneOf(site.timezone()), policyRow.policy(),
                calendar, site.calendarCode());
        List<int[]> collectorRows = jdbc.query(
                "SELECT COUNT(*), COALESCE(SUM(CASE WHEN status = 'online' THEN 1 ELSE 0 END), 0), MAX(last_heartbeat_at) "
                        + "FROM collector WHERE site_id = ? AND revoked_at IS NULL",
                (rs, i) -> new int[]{rs.getInt(1), rs.getInt(2)}, id);
        // 无采集器时 MAX 返回 SQL NULL，queryForObject 直接得到 null（不能把 null 放进流再 findFirst，会抛 NPE）
        Long lastHeartbeat = jdbc.queryForObject(
                "SELECT MAX(last_heartbeat_at) FROM collector WHERE site_id = ? AND revoked_at IS NULL", Long.class, id);
        int cTotal = collectorRows.isEmpty() ? 0 : collectorRows.get(0)[0];
        int cOnline = collectorRows.isEmpty() ? 0 : collectorRows.get(0)[1];
        String channelStatus = cTotal == 0 ? "none" : (cOnline > 0 ? "online" : "offline");
        CollectorStats collectorStats = new CollectorStats(cTotal, cOnline, lastHeartbeat, channelStatus);
        List<int[]> deviceRows = jdbc.query(
                "SELECT COUNT(*), COALESCE(SUM(CASE WHEN last_status = 'online' THEN 1 ELSE 0 END), 0), "
                        + "COALESCE(SUM(CASE WHEN last_status = 'offline' THEN 1 ELSE 0 END), 0) "
                        + "FROM device WHERE site_id = ? AND deleted_at IS NULL",
                (rs, i) -> new int[]{rs.getInt(1), rs.getInt(2), rs.getInt(3)}, id);
        DeviceStats deviceStats = deviceRows.isEmpty()
                ? new DeviceStats(0, 0, 0)
                : new DeviceStats(deviceRows.get(0)[0], deviceRows.get(0)[1], deviceRows.get(0)[2]);
        TimeSlot slot = decision.slot();
        return ApiResponse.ok(new SiteStatusView(site.id(), site.code(), site.name(), site.accessMode(), slot.name(),
                slot.getLabel(), slot.isProtected(), decision.nextSwitchAt().toEpochMilli(), decision.tradingDay(),
                policyRow.policy().id(), policyRow.version(), collectorStats, deviceStats, tunnelView(loadTunnelRow(id)),
                tunnels.status(id).orElse(null), now));
    }

    @PostMapping("/{id}/collector-token")
    public ApiResponse<EnrollTokenView> createCollectorToken(@PathVariable String id,
                                                              @RequestBody(required = false) CollectorTokenRequest request,
                                                              HttpServletRequest http) {
        AuthPrincipal principal = AuthContext.requirePermission(Permissions.SITE_MANAGE);
        requireSite(id);
        int ttlSeconds = Validate.intRange(request == null ? null : request.ttlSeconds(), "ttlSeconds", 60, 604_800, 86_400);
        CollectorService.EnrollToken token = collectors.createEnrollToken(id, principal.actorId(), ttlSeconds * 1000L);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("siteId", id);
        after.put("expiresAt", token.expiresAt());
        audit.record(id, principal.actorId(), "collector_token.create", "collector_token", token.id(), null, after,
                ClientIp.of(http), TraceContext.traceId());
        return ApiResponse.ok(new EnrollTokenView(token.id(), token.siteId(), token.token(), token.expiresAt()));
    }

    // ------------------------------------------------------------------
    // 内部方法
    // ------------------------------------------------------------------

    private SiteRow requireSite(String id) {
        List<SiteRow> rows = jdbc.query("SELECT " + SITE_COLS + " FROM site WHERE id = ? AND deleted_at IS NULL",
                (rs, i) -> mapSite(rs), id);
        if (rows.isEmpty()) {
            throw ApiException.notFound("站点不存在：" + id);
        }
        AuthContext.requireSite(id);
        return rows.get(0);
    }

    private static SiteRow mapSite(ResultSet rs) throws SQLException {
        return new SiteRow(rs.getString("id"), rs.getString("code"), rs.getString("name"), rs.getString("timezone"),
                rs.getString("access_mode"), rs.getString("calendar_code"), rs.getString("policy_id"), rs.getString("status"),
                rs.getLong("created_at"), nullableLong(rs, "updated_at"));
    }

    private SiteView view(SiteRow r) {
        return new SiteView(r.id(), r.code(), r.name(), r.timezone(), r.accessMode(), r.calendarCode(), r.policyId(),
                r.status(), tunnelView(loadTunnelRow(r.id())), r.createdAt(), r.updatedAt());
    }

    private TunnelRow loadTunnelRow(String siteId) {
        List<TunnelRow> rows = jdbc.query("SELECT " + TUNNEL_COLS + " FROM site_tunnel WHERE site_id = ?",
                (rs, i) -> new TunnelRow(rs.getString("id"), rs.getString("direction"), rs.getString("ssh_host"),
                        rs.getInt("ssh_port"), rs.getString("ssh_user"), rs.getString("key_ref"),
                        rs.getString("host_key_fingerprint"), rs.getString("local_bind"), rs.getString("remote_forward"),
                        rs.getInt("keepalive_interval_sec"), rs.getInt("keepalive_count_max"), rs.getInt("enabled") != 0,
                        rs.getString("site_token_ref")),
                siteId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static TunnelView tunnelView(TunnelRow t) {
        if (t == null) {
            return null;
        }
        return new TunnelView(t.id, t.direction, t.sshHost, t.sshPort, t.sshUser, t.keyRef, t.hostKeyFingerprint,
                t.localBind, t.remoteForward, t.keepaliveIntervalSec, t.keepaliveCountMax, t.enabled, t.siteTokenRef);
    }

    private static TunnelRow validateTunnel(TunnelRequest r) {
        String direction = r.direction() == null || r.direction().isBlank() ? "center_dials" : Validate.oneOf(r.direction().trim(), "tunnel.direction", DIRECTIONS);
        String sshHost = Validate.text(r.sshHost(), "tunnel.sshHost", 255);
        int sshPort = Validate.intRange(r.sshPort(), "tunnel.sshPort", 1, 65535, 22);
        String sshUser = Validate.text(r.sshUser(), "tunnel.sshUser", 64);
        String keyRef = Validate.optional(r.keyRef(), "tunnel.keyRef", 255);
        String fingerprint = Validate.optional(r.hostKeyFingerprint(), "tunnel.hostKeyFingerprint", 128);
        String localBind = r.localBind() == null || r.localBind().isBlank() ? "127.0.0.1:18443" : Validate.text(r.localBind(), "tunnel.localBind", 128);
        String remoteForward = r.remoteForward() == null || r.remoteForward().isBlank() ? "127.0.0.1:8443" : Validate.text(r.remoteForward(), "tunnel.remoteForward", 128);
        int keepaliveInterval = Validate.intRange(r.keepaliveIntervalSec(), "tunnel.keepaliveIntervalSec", 5, 600, 30);
        int keepaliveCount = Validate.intRange(r.keepaliveCountMax(), "tunnel.keepaliveCountMax", 1, 20, 3);
        boolean enabled = r.enabled() == null || r.enabled();
        String siteTokenRef = Validate.optional(r.siteTokenRef(), "tunnel.siteTokenRef", 255);
        if (siteTokenRef != null) {
            siteTokenRef = SecretStore.normalizeRef(siteTokenRef);
        }
        return new TunnelRow(null, direction, sshHost, sshPort, sshUser, keyRef, fingerprint, localBind, remoteForward,
                keepaliveInterval, keepaliveCount, enabled, siteTokenRef);
    }

    private void insertTunnel(String siteId, TunnelRow t, long now) {
        jdbc.update("INSERT INTO site_tunnel (id, site_id, direction, ssh_host, ssh_port, ssh_user, key_ref, host_key_fingerprint, "
                        + "local_bind, remote_forward, keepalive_interval_sec, keepalive_count_max, enabled, created_at, updated_at, site_token_ref) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                Ids.newId(Ids.TUNNEL), siteId, t.direction, t.sshHost, t.sshPort, t.sshUser, t.keyRef, t.hostKeyFingerprint,
                t.localBind, t.remoteForward, t.keepaliveIntervalSec, t.keepaliveCountMax, t.enabled ? 1 : 0, now, now, t.siteTokenRef);
    }

    private static String validateTimezone(String timezone) {
        try {
            ZoneId.of(timezone);
            return timezone;
        } catch (RuntimeException e) {
            throw ApiException.validation("timezone 无效：" + timezone);
        }
    }

    private void requirePolicyExists(String policyId) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM trade_policy WHERE id = ?", Long.class, policyId);
        if (n == null || n == 0) {
            throw ApiException.validation("交易策略不存在：" + policyId);
        }
    }

    private static ZoneId zoneOf(String timezone) {
        try {
            return timezone == null || timezone.isBlank() ? ZoneId.of("Asia/Shanghai") : ZoneId.of(timezone.trim());
        } catch (RuntimeException e) {
            return ZoneId.of("Asia/Shanghai");
        }
    }

    private static String escapeLike(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long v = rs.getLong(column);
        return rs.wasNull() ? null : v;
    }

    private record SiteRow(String id, String code, String name, String timezone, String accessMode, String calendarCode,
                           String policyId, String status, long createdAt, Long updatedAt) {
    }

    private record TunnelRow(String id, String direction, String sshHost, int sshPort, String sshUser, String keyRef,
                             String hostKeyFingerprint, String localBind, String remoteForward, int keepaliveIntervalSec,
                             int keepaliveCountMax, boolean enabled, String siteTokenRef) {
    }
}
