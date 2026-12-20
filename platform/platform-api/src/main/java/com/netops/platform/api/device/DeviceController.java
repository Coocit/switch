package com.netops.platform.api.device;

import com.netops.platform.api.common.ApiResponse;
import com.netops.platform.api.common.ClientIp;
import com.netops.platform.api.common.IpLiteral;
import com.netops.platform.api.common.TraceContext;
import com.netops.platform.api.common.Validate;
import com.netops.platform.api.security.AuthContext;
import com.netops.platform.api.security.AuthPrincipal;
import com.netops.platform.api.security.Permissions;
import com.netops.platform.core.audit.AuditService;
import com.netops.platform.core.collector.DeviceProfileResolver;
import com.netops.platform.core.common.ApiException;
import com.netops.platform.core.common.Ids;
import com.netops.platform.core.common.PageResult;
import com.netops.platform.core.profile.ProfileService;
import jakarta.servlet.http.HttpServletRequest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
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
 * 设备台账：列表 / 新建 / 详情 / 修改 / 软删除、批量导入（预检 + 导入）、端口列表、指标序列。
 *
 * <ul>
 *   <li>凭据只以引用形式（{@code secret://} 或 {@code cred://}）保存与返回，接口不接收也不回显明文；</li>
 *   <li>同一站点下管理 IP 不可重复（软删除后释放），重复返回 409 NOP-3101；</li>
 *   <li>列表与单对象访问均按站点范围过滤 / 校验。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/devices")
public class DeviceController {

    private static final Set<String> CATEGORIES = Set.of("network", "host", "ap", "aux");
    private static final Set<String> SNMP_VERSIONS = Set.of("v1", "v2c", "v3");
    private static final Set<String> HA_ROLES = Set.of("primary", "secondary", "unknown");
    private static final Set<String> STATUS_FILTERS = Set.of("online", "offline", "unknown");
    private static final Pattern CREDENTIAL_REF = Pattern.compile("^(secret|cred)://\\S+$");
    private static final Pattern METRIC_NAME = Pattern.compile("^[A-Za-z0-9_][A-Za-z0-9_.-]{0,99}$");
    private static final String COLS = "id, site_id, name, mgmt_ip, category, vendor, model, profile_code, profile_version, "
            + "snmp_version, credential_ref, area_id, group_id, ha_group_id, ha_role, is_critical, enabled, last_seen_at, "
            + "last_status, created_at, updated_at";
    private static final int MAX_IMPORT_ITEMS = 5000;
    private static final int MAX_METRIC_POINTS = 50_000;
    private static final int MAX_BUCKETS = 5_000;
    private static final long MAX_METRIC_RANGE_MS = 31L * 24 * 3600 * 1000;
    private static final long DEFAULT_METRIC_RANGE_MS = 3600_000L;

    private final JdbcTemplate jdbc;
    private final AuditService audit;
    private final Clock clock;
    private final ProfileService profiles;
    private final DeviceProfileResolver profileResolver;

    public DeviceController(JdbcTemplate jdbc, AuditService audit, Clock clock, ProfileService profiles,
                            DeviceProfileResolver profileResolver) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.clock = clock;
        this.profiles = profiles;
        this.profileResolver = profileResolver;
    }

    // ------------------------------------------------------------------
    // 视图与请求体
    // ------------------------------------------------------------------

    public record DeviceView(String id, String siteId, String name, String mgmtIp, String category, String vendor,
                             String model, String profileCode, String profileVersion, String effectiveProfile,
                             String snmpVersion, String credentialRef, boolean credentialConfigured,
                             String areaId, String groupId, String haGroupId, String haRole, boolean critical,
                             boolean enabled, Long lastSeenAt, String lastStatus, long createdAt, Long updatedAt) {
    }

    public record DeviceRequest(String siteId, String name, String mgmtIp, String category, String vendor, String model,
                                String profileCode, String profileVersion, String snmpVersion, String credentialRef,
                                String areaId, String groupId, String haGroupId, String haRole, Boolean critical,
                                Boolean enabled) {
    }

    public record ImportItem(String name, String mgmtIp, String category, String vendor, String model, String profileCode,
                             String profileVersion, String snmpVersion, String credentialRef, String areaId,
                             String groupId, String haGroupId, String haRole, Boolean critical, Boolean enabled) {
    }

    public record ImportRequest(String siteId, Boolean dryRun, List<ImportItem> items) {
    }

    public record ImportError(int index, String mgmtIp, String code, String message) {
    }

    public record ImportResult(String siteId, boolean dryRun, int total, int valid, int created, int skipped,
                               List<ImportError> errors) {
    }

    public record PortView(long id, int ifIndex, String ifName, String ifDescr, String adminStatus, String operStatus,
                           Integer speedMbps, boolean monitorLog, boolean monitorAlarm, boolean monitorTraffic,
                           Long updatedAt) {
    }

    public record DevicePortsView(String deviceId, String haRole, boolean directlyCollected, List<PortView> items) {
    }

    public record MetricPoint(long at, Double value) {
    }

    public record MetricSeriesView(String deviceId, String metric, long portId, long from, long to, Integer step,
                                   List<MetricPoint> points) {
    }

    // ------------------------------------------------------------------
    // 台账接口
    // ------------------------------------------------------------------

    @GetMapping
    public ApiResponse<PageResult<DeviceView>> list(@RequestParam(required = false) String siteId,
                                                    @RequestParam(required = false) String category,
                                                    @RequestParam(required = false) String keyword,
                                                    @RequestParam(required = false) String haGroupId,
                                                    @RequestParam(required = false) String status,
                                                    @RequestParam(required = false) Integer page,
                                                    @RequestParam(required = false) Integer size) {
        AuthContext.requirePermission(Permissions.DEVICE_READ);
        int p = Validate.page(page);
        int s = Validate.size(size);
        String siteFilter = Validate.optional(siteId, "siteId", 64);
        List<String> allowed;
        if (siteFilter != null) {
            AuthContext.requireSite(siteFilter);
            allowed = List.of(siteFilter);
        } else {
            allowed = AuthContext.siteFilter();
        }
        if (allowed != null && allowed.isEmpty()) {
            return ApiResponse.ok(new PageResult<>(List.of(), 0, p, s));
        }
        StringBuilder where = new StringBuilder(" WHERE deleted_at IS NULL");
        List<Object> args = new ArrayList<>();
        if (allowed != null) {
            where.append(" AND site_id IN (").append(String.join(", ", Collections.nCopies(allowed.size(), "?"))).append(")");
            args.addAll(allowed);
        }
        String cat = Validate.optional(category, "category", 16);
        if (cat != null) {
            Validate.oneOf(cat, "category", CATEGORIES);
            where.append(" AND category = ?");
            args.add(cat);
        }
        String group = Validate.optional(haGroupId, "haGroupId", 64);
        if (group != null) {
            where.append(" AND ha_group_id = ?");
            args.add(group);
        }
        String st = Validate.optional(status, "status", 16);
        if (st != null) {
            Validate.oneOf(st, "status", STATUS_FILTERS);
            if ("unknown".equals(st)) {
                where.append(" AND last_status IS NULL");
            } else {
                where.append(" AND last_status = ?");
                args.add(st);
            }
        }
        if (keyword != null && !keyword.isBlank()) {
            String like = "%" + escapeLike(keyword.trim().toLowerCase()) + "%";
            where.append(" AND (lower(name) LIKE ? ESCAPE '\\' OR lower(mgmt_ip) LIKE ? ESCAPE '\\')");
            args.add(like);
            args.add(like);
        }
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM device" + where, Long.class, args.toArray());
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(s);
        pageArgs.add((long) (p - 1) * s);
        List<DeviceRow> rows = jdbc.query("SELECT " + COLS + " FROM device" + where + " ORDER BY site_id, name, id LIMIT ? OFFSET ?",
                (rs, i) -> mapRow(rs), pageArgs.toArray());
        List<DeviceView> items = new ArrayList<>(rows.size());
        for (DeviceRow r : rows) {
            items.add(view(r));
        }
        return ApiResponse.ok(new PageResult<>(items, total == null ? 0 : total, p, s));
    }

    @PostMapping
    @Transactional
    public ApiResponse<DeviceView> create(@RequestBody(required = false) DeviceRequest request, HttpServletRequest http) {
        AuthPrincipal principal = AuthContext.requirePermission(Permissions.DEVICE_WRITE);
        if (request == null) {
            throw ApiException.validation("请求体不能为空");
        }
        String siteId = Validate.text(request.siteId(), "siteId", 64);
        requireSiteExists(siteId);
        AuthContext.requireSite(siteId);
        DeviceValues values = resolveForCreate(request, siteId);
        ensureUniqueIp(siteId, values.mgmtIp(), null);
        long now = clock.millis();
        String id = Ids.newId(Ids.DEVICE);
        insertDevice(id, values, siteId, principal.actorId(), now);
        DeviceView after = view(requireDevice(id));
        audit.record(siteId, principal.actorId(), "device.create", "device", id, null, after,
                ClientIp.of(http), TraceContext.traceId());
        return ApiResponse.ok(after);
    }

    @GetMapping("/{id}")
    public ApiResponse<DeviceView> get(@PathVariable String id) {
        AuthContext.requirePermission(Permissions.DEVICE_READ);
        return ApiResponse.ok(view(requireDevice(id)));
    }

    @PutMapping("/{id}")
    @Transactional
    public ApiResponse<DeviceView> update(@PathVariable String id, @RequestBody(required = false) DeviceRequest request,
                                          HttpServletRequest http) {
        AuthPrincipal principal = AuthContext.requirePermission(Permissions.DEVICE_WRITE);
        DeviceRow before = requireDevice(id);
        if (request == null) {
            throw ApiException.validation("请求体不能为空");
        }
        if (request.siteId() != null && !request.siteId().isBlank() && !request.siteId().trim().equals(before.siteId())) {
            throw ApiException.validation("不支持修改设备所属站点");
        }
        String name = request.name() == null ? before.name() : Validate.text(request.name(), "name", 128);
        String mgmtIp = request.mgmtIp() == null ? before.mgmtIp() : validateIp(request.mgmtIp());
        String category = request.category() == null ? before.category() : Validate.oneOf(request.category().trim(), "category", CATEGORIES);
        String vendor = request.vendor() == null ? before.vendor() : Validate.optional(request.vendor(), "vendor", 64);
        String model = request.model() == null ? before.model() : Validate.optional(request.model(), "model", 128);
        String profileCode = request.profileCode() == null ? before.profileCode()
                : validateProfileCode(Validate.optional(request.profileCode(), "profileCode", 64));
        String profileVersion = request.profileVersion() == null ? before.profileVersion()
                : Validate.optional(request.profileVersion(), "profileVersion", 64);
        String snmpVersion = request.snmpVersion() == null ? before.snmpVersion()
                : Validate.optional(request.snmpVersion(), "snmpVersion", 8);
        if (request.snmpVersion() != null && snmpVersion != null) {
            Validate.oneOf(snmpVersion, "snmpVersion", SNMP_VERSIONS);
        }
        String credentialRef = request.credentialRef() == null ? before.credentialRef()
                : validateCredentialRef(Validate.optional(request.credentialRef(), "credentialRef", 255));
        String areaId = request.areaId() == null ? before.areaId() : Validate.optional(request.areaId(), "areaId", 64);
        String groupId = request.groupId() == null ? before.groupId() : Validate.optional(request.groupId(), "groupId", 64);
        String haGroupId = request.haGroupId() == null ? before.haGroupId()
                : Validate.optional(request.haGroupId(), "haGroupId", 64);
        String haRole = request.haRole() == null ? before.haRole() : Validate.optional(request.haRole(), "haRole", 16);
        if (haGroupId == null && request.haRole() == null) {
            haRole = null; // 移出 HA 组时一并清空角色
        }
        if (haRole != null) {
            Validate.oneOf(haRole, "haRole", HA_ROLES);
        }
        if (haGroupId == null && haRole != null) {
            throw ApiException.validation("指定 haRole 时必须同时指定 haGroupId");
        }
        if (haGroupId != null && !haGroupId.equals(before.haGroupId())) {
            requireHaGroupInSite(haGroupId, before.siteId());
        }
        boolean critical = request.critical() == null ? before.critical() : request.critical();
        boolean enabled = request.enabled() == null ? before.enabled() : request.enabled();
        ensureUniqueIp(before.siteId(), mgmtIp, id);

        long now = clock.millis();
        jdbc.update("UPDATE device SET name = ?, mgmt_ip = ?, category = ?, vendor = ?, model = ?, profile_code = ?, "
                        + "profile_version = ?, snmp_version = ?, credential_ref = ?, area_id = ?, group_id = ?, "
                        + "ha_group_id = ?, ha_role = ?, is_critical = ?, enabled = ?, updated_at = ?, updated_by = ? WHERE id = ?",
                name, mgmtIp, category, vendor, model, profileCode, profileVersion, snmpVersion, credentialRef, areaId, groupId,
                haGroupId, haRole, critical ? 1 : 0, enabled ? 1 : 0, now, principal.actorId(), id);
        DeviceView beforeView = view(before);
        DeviceView afterView = view(requireDevice(id));
        audit.record(before.siteId(), principal.actorId(), "device.update", "device", id, beforeView, afterView,
                ClientIp.of(http), TraceContext.traceId());
        return ApiResponse.ok(afterView);
    }

    @DeleteMapping("/{id}")
    @Transactional
    public ApiResponse<Void> delete(@PathVariable String id, HttpServletRequest http) {
        AuthPrincipal principal = AuthContext.requirePermission(Permissions.DEVICE_WRITE);
        DeviceRow before = requireDevice(id);
        DeviceView beforeView = view(before);
        long now = clock.millis();
        jdbc.update("UPDATE device SET deleted_at = ?, updated_at = ?, updated_by = ? WHERE id = ?",
                now, now, principal.actorId(), id);
        // 清理拓扑中对该设备的引用，避免残留悬空节点与连线
        jdbc.update("DELETE FROM topology_node WHERE device_id = ?", id);
        jdbc.update("DELETE FROM topology_link WHERE src_device_id = ? OR dst_device_id = ?", id, id);
        audit.record(before.siteId(), principal.actorId(), "device.delete", "device", id, beforeView, null,
                ClientIp.of(http), TraceContext.traceId());
        return ApiResponse.ok(null);
    }

    @PostMapping("/import")
    @Transactional
    public ApiResponse<ImportResult> importDevices(@RequestBody(required = false) ImportRequest request,
                                                   HttpServletRequest http) {
        AuthPrincipal principal = AuthContext.requirePermission(Permissions.DEVICE_WRITE);
        if (request == null) {
            throw ApiException.validation("请求体不能为空");
        }
        String siteId = Validate.text(request.siteId(), "siteId", 64);
        requireSiteExists(siteId);
        AuthContext.requireSite(siteId);
        if (request.items() == null || request.items().isEmpty()) {
            throw ApiException.validation("导入列表为空");
        }
        if (request.items().size() > MAX_IMPORT_ITEMS) {
            throw ApiException.validation("单次导入不能超过 " + MAX_IMPORT_ITEMS + " 台设备");
        }
        boolean dryRun = Boolean.TRUE.equals(request.dryRun());
        long now = clock.millis();
        String actor = principal.actorId();
        Set<String> seenIps = new HashSet<>(jdbc.query(
                "SELECT mgmt_ip FROM device WHERE site_id = ? AND deleted_at IS NULL", (rs, i) -> rs.getString(1), siteId));
        List<ImportError> errors = new ArrayList<>();
        int valid = 0;
        int created = 0;
        int index = 0;
        for (ImportItem item : request.items()) {
            String rawIp = item == null || item.mgmtIp() == null ? null : item.mgmtIp().trim();
            try {
                if (item == null) {
                    throw ApiException.validation("列表项为空");
                }
                String name = item.name() == null || item.name().isBlank() ? rawIp : item.name();
                DeviceRequest req = new DeviceRequest(siteId, name, item.mgmtIp(), item.category(), item.vendor(), item.model(),
                        item.profileCode(), item.profileVersion(), item.snmpVersion(), item.credentialRef(), item.areaId(),
                        item.groupId(), item.haGroupId(), item.haRole(), item.critical(), item.enabled());
                DeviceValues values = resolveForCreate(req, siteId);
                if (seenIps.contains(values.mgmtIp())) {
                    errors.add(new ImportError(index, values.mgmtIp(), "DUPLICATE", "设备已存在：" + values.mgmtIp()));
                } else {
                    valid++;
                    seenIps.add(values.mgmtIp());
                    if (!dryRun) {
                        insertDevice(Ids.newId(Ids.DEVICE), values, siteId, actor, now);
                        created++;
                    }
                }
            } catch (ApiException e) {
                errors.add(new ImportError(index, rawIp, e.getCode(), e.getMessage()));
            }
            index++;
        }
        ImportResult result = new ImportResult(siteId, dryRun, request.items().size(), valid, created, errors.size(),
                List.copyOf(errors));
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("siteId", siteId);
        snapshot.put("dryRun", dryRun);
        snapshot.put("total", result.total());
        snapshot.put("valid", valid);
        snapshot.put("created", created);
        snapshot.put("skipped", errors.size());
        audit.record(siteId, actor, "device.import", "site", siteId, null, snapshot,
                ClientIp.of(http), TraceContext.traceId());
        return ApiResponse.ok(result);
    }

    // ------------------------------------------------------------------
    // 端口与指标
    // ------------------------------------------------------------------

    @GetMapping("/{id}/ports")
    public ApiResponse<DevicePortsView> ports(@PathVariable String id) {
        AuthContext.requirePermission(Permissions.DEVICE_READ);
        DeviceRow device = requireDevice(id);
        List<PortView> items = jdbc.query(
                "SELECT id, if_index, if_name, if_descr, admin_status, oper_status, speed_mbps, monitor_log, monitor_alarm, "
                        + "monitor_traffic, updated_at FROM device_port WHERE device_id = ? ORDER BY if_index",
                (rs, i) -> new PortView(
                        rs.getLong("id"), rs.getInt("if_index"), rs.getString("if_name"), rs.getString("if_descr"),
                        rs.getString("admin_status"), rs.getString("oper_status"), nullableInt(rs, "speed_mbps"),
                        rs.getInt("monitor_log") != 0, rs.getInt("monitor_alarm") != 0, rs.getInt("monitor_traffic") != 0,
                        nullableLong(rs, "updated_at")),
                id);
        // HA 备机不做直采（经主设备汇总），端口页据此标注“未直采”
        boolean directlyCollected = !"secondary".equalsIgnoreCase(device.haRole());
        return ApiResponse.ok(new DevicePortsView(device.id(), device.haRole(), directlyCollected, items));
    }

    @GetMapping("/{id}/metrics")
    public ApiResponse<MetricSeriesView> metrics(@PathVariable String id,
                                                 @RequestParam String metric,
                                                 @RequestParam(required = false) Long from,
                                                 @RequestParam(required = false) Long to,
                                                 @RequestParam(required = false) Integer step,
                                                 @RequestParam(required = false) Long portId) {
        AuthContext.requirePermission(Permissions.DEVICE_READ);
        requireDevice(id);
        String metricName = Validate.text(metric, "metric", 100);
        if (!METRIC_NAME.matcher(metricName).matches()) {
            throw ApiException.validation("metric 名称无效：" + metricName);
        }
        long now = clock.millis();
        long toMs = to == null ? now : to;
        long fromMs = from == null ? toMs - DEFAULT_METRIC_RANGE_MS : from;
        if (fromMs >= toMs) {
            throw ApiException.validation("from 必须早于 to");
        }
        long window = toMs - fromMs;
        if (window > MAX_METRIC_RANGE_MS) {
            throw ApiException.validation("查询时间范围不能超过 31 天");
        }
        long pid = portId == null ? 0L : portId;
        if (pid < 0) {
            throw ApiException.validation("portId 不能为负数");
        }
        Integer stepSec = null;
        long stepMs = 0;
        if (step != null) {
            if (step < 1 || step > 86_400) {
                throw ApiException.validation("step 取值范围为 1–86400（秒）");
            }
            stepMs = step * 1000L;
            if (window / stepMs > MAX_BUCKETS) {
                throw ApiException.validation("step 过小：聚合桶数超过 " + MAX_BUCKETS + "，请增大 step 或缩小时间范围");
            }
            stepSec = step;
        }
        List<MetricPoint> raw = jdbc.query(
                "SELECT at, value FROM metric_point WHERE device_id = ? AND metric = ? AND port_id = ? AND at >= ? AND at <= ? "
                        + "ORDER BY at ASC LIMIT ?",
                (rs, i) -> new MetricPoint(rs.getLong(1), rs.getObject(2) == null ? null : rs.getDouble(2)),
                id, metricName, pid, fromMs, toMs, MAX_METRIC_POINTS + 1);
        if (raw.size() > MAX_METRIC_POINTS) {
            throw ApiException.validation("数据点过多（超过 " + MAX_METRIC_POINTS + " 个），请指定 step 聚合或缩小时间范围");
        }
        List<MetricPoint> points;
        if (stepSec == null) {
            points = raw;
        } else {
            Map<Long, double[]> buckets = new TreeMap<>();
            for (MetricPoint pt : raw) {
                if (pt.value() == null) {
                    continue;
                }
                long bucket = fromMs + ((pt.at() - fromMs) / stepMs) * stepMs;
                double[] acc = buckets.computeIfAbsent(bucket, k -> new double[2]);
                acc[0] += pt.value();
                acc[1] += 1;
            }
            points = new ArrayList<>(buckets.size());
            for (Map.Entry<Long, double[]> e : buckets.entrySet()) {
                double avg = e.getValue()[0] / e.getValue()[1];
                points.add(new MetricPoint(e.getKey(), Math.round(avg * 1e6) / 1e6));
            }
        }
        return ApiResponse.ok(new MetricSeriesView(id, metricName, pid, fromMs, toMs, stepSec, points));
    }

    // ------------------------------------------------------------------
    // 内部方法
    // ------------------------------------------------------------------

    private DeviceView view(DeviceRow r) {
        String effective = profileResolver.resolve(r.profileCode(), r.model(), r.profileVersion()).code();
        return new DeviceView(r.id(), r.siteId(), r.name(), r.mgmtIp(), r.category(), r.vendor(), r.model(),
                r.profileCode(), r.profileVersion(), effective, r.snmpVersion(), r.credentialRef(),
                r.credentialRef() != null && !r.credentialRef().isBlank(), r.areaId(), r.groupId(), r.haGroupId(),
                r.haRole(), r.critical(), r.enabled(), r.lastSeenAt(), r.lastStatus(), r.createdAt(), r.updatedAt());
    }

    private DeviceRow requireDevice(String id) {
        List<DeviceRow> rows = jdbc.query("SELECT " + COLS + " FROM device WHERE id = ? AND deleted_at IS NULL",
                (rs, i) -> mapRow(rs), id);
        if (rows.isEmpty()) {
            throw ApiException.notFound("设备不存在：" + id);
        }
        AuthContext.requireSite(rows.get(0).siteId());
        return rows.get(0);
    }

    private static DeviceRow mapRow(ResultSet rs) throws SQLException {
        return new DeviceRow(
                rs.getString("id"), rs.getString("site_id"), rs.getString("name"), rs.getString("mgmt_ip"),
                rs.getString("category"), rs.getString("vendor"), rs.getString("model"), rs.getString("profile_code"),
                rs.getString("profile_version"), rs.getString("snmp_version"), rs.getString("credential_ref"),
                rs.getString("area_id"), rs.getString("group_id"), rs.getString("ha_group_id"), rs.getString("ha_role"),
                rs.getInt("is_critical") != 0, rs.getInt("enabled") != 0, nullableLong(rs, "last_seen_at"),
                rs.getString("last_status"), rs.getLong("created_at"), nullableLong(rs, "updated_at"));
    }

    private DeviceValues resolveForCreate(DeviceRequest req, String siteId) {
        String name = Validate.text(req.name(), "name", 128);
        String mgmtIp = validateIp(req.mgmtIp());
        String category = req.category() == null || req.category().isBlank() ? "network"
                : Validate.oneOf(req.category().trim(), "category", CATEGORIES);
        String vendor = Validate.optional(req.vendor(), "vendor", 64);
        String model = Validate.optional(req.model(), "model", 128);
        String profileCode = validateProfileCode(Validate.optional(req.profileCode(), "profileCode", 64));
        String profileVersion = Validate.optional(req.profileVersion(), "profileVersion", 64);
        String snmpVersion = Validate.optional(req.snmpVersion(), "snmpVersion", 8);
        if (snmpVersion != null) {
            Validate.oneOf(snmpVersion, "snmpVersion", SNMP_VERSIONS);
        }
        String credentialRef = validateCredentialRef(Validate.optional(req.credentialRef(), "credentialRef", 255));
        String areaId = Validate.optional(req.areaId(), "areaId", 64);
        String groupId = Validate.optional(req.groupId(), "groupId", 64);
        String haGroupId = Validate.optional(req.haGroupId(), "haGroupId", 64);
        String haRole = Validate.optional(req.haRole(), "haRole", 16);
        if (haRole != null) {
            Validate.oneOf(haRole, "haRole", HA_ROLES);
        }
        if (haGroupId == null && haRole != null) {
            throw ApiException.validation("指定 haRole 时必须同时指定 haGroupId");
        }
        if (haGroupId != null) {
            requireHaGroupInSite(haGroupId, siteId);
        }
        boolean critical = Boolean.TRUE.equals(req.critical());
        boolean enabled = req.enabled() == null || req.enabled();
        return new DeviceValues(name, mgmtIp, category, vendor, model, profileCode, profileVersion, snmpVersion,
                credentialRef, areaId, groupId, haGroupId, haRole, critical, enabled);
    }

    private void insertDevice(String id, DeviceValues v, String siteId, String actor, long now) {
        jdbc.update("INSERT INTO device (id, site_id, name, mgmt_ip, category, vendor, model, profile_code, profile_version, "
                        + "snmp_version, credential_ref, area_id, group_id, ha_group_id, ha_role, is_critical, enabled, "
                        + "created_at, created_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, siteId, v.name(), v.mgmtIp(), v.category(), v.vendor(), v.model(), v.profileCode(), v.profileVersion(),
                v.snmpVersion(), v.credentialRef(), v.areaId(), v.groupId(), v.haGroupId(), v.haRole(),
                v.critical() ? 1 : 0, v.enabled() ? 1 : 0, now, actor);
    }

    private static String validateIp(String value) {
        String ip = Validate.text(value, "mgmtIp", 64);
        if (!IpLiteral.isValid(ip)) {
            throw ApiException.validation("mgmtIp 不是合法的 IP 地址：" + ip);
        }
        return ip;
    }

    private String validateProfileCode(String code) {
        if (code == null) {
            return null;
        }
        try {
            profiles.get(code);
            return code;
        } catch (ApiException e) {
            throw ApiException.validation("Profile 不存在：" + code);
        }
    }

    private static String validateCredentialRef(String ref) {
        if (ref == null) {
            return null;
        }
        if (!CREDENTIAL_REF.matcher(ref).matches()) {
            throw ApiException.validation("credentialRef 必须为 secret:// 或 cred:// 引用，不能填写明文凭据");
        }
        return ref;
    }

    private void requireSiteExists(String siteId) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM site WHERE id = ? AND deleted_at IS NULL", Long.class, siteId);
        if (n == null || n == 0) {
            throw ApiException.notFound("站点不存在：" + siteId);
        }
    }

    private void requireHaGroupInSite(String haGroupId, String siteId) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM ha_group WHERE id = ? AND site_id = ?", Long.class, haGroupId, siteId);
        if (n == null || n == 0) {
            throw ApiException.validation("HA 组不存在或不属于该站点：" + haGroupId);
        }
    }

    private void ensureUniqueIp(String siteId, String mgmtIp, String excludeId) {
        Long n;
        if (excludeId == null) {
            n = jdbc.queryForObject("SELECT COUNT(*) FROM device WHERE site_id = ? AND mgmt_ip = ? AND deleted_at IS NULL",
                    Long.class, siteId, mgmtIp);
        } else {
            n = jdbc.queryForObject("SELECT COUNT(*) FROM device WHERE site_id = ? AND mgmt_ip = ? AND deleted_at IS NULL AND id <> ?",
                    Long.class, siteId, mgmtIp, excludeId);
        }
        if (n != null && n > 0) {
            throw ApiException.conflict("设备已存在：站点下已存在管理 IP " + mgmtIp);
        }
    }

    private static String escapeLike(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long v = rs.getLong(column);
        return rs.wasNull() ? null : v;
    }

    private static Integer nullableInt(ResultSet rs, String column) throws SQLException {
        int v = rs.getInt(column);
        return rs.wasNull() ? null : v;
    }

    private record DeviceRow(String id, String siteId, String name, String mgmtIp, String category, String vendor,
                             String model, String profileCode, String profileVersion, String snmpVersion,
                             String credentialRef, String areaId, String groupId, String haGroupId, String haRole,
                             boolean critical, boolean enabled, Long lastSeenAt, String lastStatus, long createdAt,
                             Long updatedAt) {
    }

    private record DeviceValues(String name, String mgmtIp, String category, String vendor, String model,
                                String profileCode, String profileVersion, String snmpVersion, String credentialRef,
                                String areaId, String groupId, String haGroupId, String haRole, boolean critical,
                                boolean enabled) {
    }
}
