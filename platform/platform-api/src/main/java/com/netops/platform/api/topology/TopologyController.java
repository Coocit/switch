package com.netops.platform.api.topology;

import com.netops.platform.api.common.ApiResponse;
import com.netops.platform.api.common.ClientIp;
import com.netops.platform.api.common.TraceContext;
import com.netops.platform.api.common.Validate;
import com.netops.platform.api.security.AuthContext;
import com.netops.platform.api.security.AuthPrincipal;
import com.netops.platform.api.security.Permissions;
import com.netops.platform.core.audit.AuditService;
import com.netops.platform.core.common.ApiException;
import com.netops.platform.core.common.Ids;
import com.netops.platform.core.event.Event;
import com.netops.platform.core.event.EventBus;
import com.netops.platform.core.event.Topics;
import jakarta.servlet.http.HttpServletRequest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
 * 拓扑接口（M0 最小集）：站点拓扑（设备节点 + 布局坐标 + 手工连线 + 区域）、节点坐标保存、手工连线增删改。
 * 每次变更发布 {@code topology.changed} 事件并通过 WebSocket 推送。
 */
@RestController
@RequestMapping("/api/v1/topology")
public class TopologyController {

    private static final Set<String> LINK_STATUSES = Set.of("active", "inactive");
    private static final String LINK_COLS = "id, site_id, src_device_id, src_port, dst_device_id, dst_port, discover_method, status, created_at, updated_at";

    private final JdbcTemplate jdbc;
    private final AuditService audit;
    private final EventBus events;
    private final Clock clock;

    public TopologyController(JdbcTemplate jdbc, AuditService audit, EventBus events, Clock clock) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.events = events;
        this.clock = clock;
    }

    public record TopologyNodeView(String deviceId, String name, String mgmtIp, String category, String vendor,
                                   String model, String haGroupId, String haRole, String lastStatus, double x, double y,
                                   int layer, String style, boolean positioned) {
    }

    public record TopologyLinkView(String id, String siteId, String srcDeviceId, String srcPort, String dstDeviceId,
                                   String dstPort, String discoverMethod, String status, Long createdAt, Long updatedAt) {
    }

    public record AreaView(String id, String siteId, String parentId, String name, int sort, String meta) {
    }

    public record TopologyView(String siteId, long generatedAt, List<TopologyNodeView> nodes,
                               List<TopologyLinkView> links, List<AreaView> areas) {
    }

    public record NodePositionRequest(Double x, Double y, Integer layer, String style) {
    }

    public record LinkRequest(String siteId, String srcDeviceId, String srcPort, String dstDeviceId, String dstPort) {
    }

    public record LinkUpdateRequest(String srcPort, String dstPort, String status) {
    }

    @GetMapping
    public ApiResponse<TopologyView> get(@RequestParam(required = false) String siteId) {
        AuthContext.requirePermission(Permissions.TOPOLOGY_READ);
        String sid = Validate.text(siteId, "siteId", 64);
        requireSiteExists(sid);
        AuthContext.requireSite(sid);
        List<TopologyNodeView> nodes = jdbc.query(
                "SELECT d.id, d.name, d.mgmt_ip, d.category, d.vendor, d.model, d.ha_group_id, d.ha_role, d.last_status, "
                        + "n.x, n.y, n.layer, n.style, CASE WHEN n.id IS NULL THEN 0 ELSE 1 END AS positioned "
                        + "FROM device d LEFT JOIN topology_node n ON n.device_id = d.id "
                        + "WHERE d.site_id = ? AND d.deleted_at IS NULL ORDER BY d.category, d.name, d.id",
                (rs, i) -> new TopologyNodeView(
                        rs.getString("id"), rs.getString("name"), rs.getString("mgmt_ip"), rs.getString("category"),
                        rs.getString("vendor"), rs.getString("model"), rs.getString("ha_group_id"), rs.getString("ha_role"),
                        rs.getString("last_status"), rs.getDouble("x"), rs.getDouble("y"), rs.getInt("layer"),
                        rs.getString("style"), rs.getInt("positioned") != 0),
                sid);
        List<TopologyLinkView> links = jdbc.query(
                "SELECT " + LINK_COLS + " FROM topology_link WHERE site_id = ? ORDER BY created_at, id",
                (rs, i) -> mapLink(rs), sid);
        List<AreaView> areas = jdbc.query(
                "SELECT id, site_id, parent_id, name, sort, meta FROM area WHERE site_id = ? ORDER BY sort, name, id",
                (rs, i) -> new AreaView(rs.getString("id"), rs.getString("site_id"), rs.getString("parent_id"),
                        rs.getString("name"), rs.getInt("sort"), rs.getString("meta")),
                sid);
        return ApiResponse.ok(new TopologyView(sid, clock.millis(), nodes, links, areas));
    }

    @PutMapping("/nodes/{deviceId}")
    @Transactional
    public ApiResponse<TopologyNodeView> saveNodePosition(@PathVariable String deviceId,
                                                          @RequestBody(required = false) NodePositionRequest request,
                                                          HttpServletRequest http) {
        AuthPrincipal principal = AuthContext.requirePermission(Permissions.TOPOLOGY_DESIGN);
        DeviceRef device = requireDevice(deviceId);
        AuthContext.requireSite(device.siteId());
        if (request == null || request.x() == null || request.y() == null) {
            throw ApiException.validation("x 与 y 不能为空");
        }
        double x = finiteCoordinate(request.x(), "x");
        double y = finiteCoordinate(request.y(), "y");
        int layer = Validate.intRange(request.layer(), "layer", 0, 100, 0);
        String style = Validate.optional(request.style(), "style", 64);
        long now = clock.millis();
        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT id, x, y, layer, style FROM topology_node WHERE device_id = ?", deviceId);
        if (existing.isEmpty()) {
            jdbc.update("INSERT INTO topology_node (id, site_id, device_id, x, y, layer, style) VALUES (?, ?, ?, ?, ?, ?, ?)",
                    Ids.newId(Ids.NODE), device.siteId(), deviceId, x, y, layer, style);
        } else {
            jdbc.update("UPDATE topology_node SET x = ?, y = ?, layer = ?, style = ? WHERE device_id = ?",
                    x, y, layer, style, deviceId);
        }
        TopologyNodeView after = nodeView(deviceId);
        audit.record(device.siteId(), principal.actorId(), "topology.node.update", "topology_node", deviceId,
                existing.isEmpty() ? null : existing.get(0), after, ClientIp.of(http), TraceContext.traceId());
        publishChanged(device.siteId(), "node.updated", Map.of("deviceId", deviceId), now);
        return ApiResponse.ok(after);
    }

    @PostMapping("/links")
    @Transactional
    public ApiResponse<TopologyLinkView> createLink(@RequestBody(required = false) LinkRequest request, HttpServletRequest http) {
        AuthPrincipal principal = AuthContext.requirePermission(Permissions.TOPOLOGY_DESIGN);
        if (request == null) {
            throw ApiException.validation("请求体不能为空");
        }
        String siteId = Validate.text(request.siteId(), "siteId", 64);
        requireSiteExists(siteId);
        AuthContext.requireSite(siteId);
        String srcId = Validate.text(request.srcDeviceId(), "srcDeviceId", 64);
        String dstId = Validate.text(request.dstDeviceId(), "dstDeviceId", 64);
        if (srcId.equals(dstId)) {
            throw ApiException.validation("连线的源设备与目的设备不能相同");
        }
        requireDeviceInSite(srcId, siteId, "srcDeviceId");
        requireDeviceInSite(dstId, siteId, "dstDeviceId");
        String srcPort = Validate.optional(request.srcPort(), "srcPort", 64);
        String dstPort = Validate.optional(request.dstPort(), "dstPort", 64);
        long now = clock.millis();
        String id = Ids.newId(Ids.LINK);
        jdbc.update("INSERT INTO topology_link (id, site_id, src_device_id, src_port, dst_device_id, dst_port, "
                        + "discover_method, status, created_at, created_by, updated_at) VALUES (?, ?, ?, ?, ?, ?, 'manual', 'active', ?, ?, ?)",
                id, siteId, srcId, srcPort, dstId, dstPort, now, principal.actorId(), now);
        TopologyLinkView after = requireLink(id);
        audit.record(siteId, principal.actorId(), "topology.link.create", "topology_link", id, null, after,
                ClientIp.of(http), TraceContext.traceId());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("linkId", id);
        payload.put("srcDeviceId", srcId);
        payload.put("dstDeviceId", dstId);
        publishChanged(siteId, "link.created", payload, now);
        return ApiResponse.ok(after);
    }

    @PutMapping("/links/{id}")
    @Transactional
    public ApiResponse<TopologyLinkView> updateLink(@PathVariable String id,
                                                    @RequestBody(required = false) LinkUpdateRequest request,
                                                    HttpServletRequest http) {
        AuthPrincipal principal = AuthContext.requirePermission(Permissions.TOPOLOGY_DESIGN);
        TopologyLinkView before = requireLink(id);
        AuthContext.requireSite(before.siteId());
        if (request == null) {
            throw ApiException.validation("请求体不能为空");
        }
        String srcPort = request.srcPort() == null ? before.srcPort() : Validate.optional(request.srcPort(), "srcPort", 64);
        String dstPort = request.dstPort() == null ? before.dstPort() : Validate.optional(request.dstPort(), "dstPort", 64);
        String status = request.status() == null ? before.status() : Validate.oneOf(request.status().trim(), "status", LINK_STATUSES);
        long now = clock.millis();
        jdbc.update("UPDATE topology_link SET src_port = ?, dst_port = ?, status = ?, updated_at = ? WHERE id = ?",
                srcPort, dstPort, status, now, id);
        TopologyLinkView after = requireLink(id);
        audit.record(before.siteId(), principal.actorId(), "topology.link.update", "topology_link", id, before, after,
                ClientIp.of(http), TraceContext.traceId());
        publishChanged(before.siteId(), "link.updated", Map.of("linkId", id), now);
        return ApiResponse.ok(after);
    }

    @DeleteMapping("/links/{id}")
    @Transactional
    public ApiResponse<Void> deleteLink(@PathVariable String id, HttpServletRequest http) {
        AuthPrincipal principal = AuthContext.requirePermission(Permissions.TOPOLOGY_DESIGN);
        TopologyLinkView before = requireLink(id);
        AuthContext.requireSite(before.siteId());
        long now = clock.millis();
        jdbc.update("DELETE FROM topology_link WHERE id = ?", id);
        audit.record(before.siteId(), principal.actorId(), "topology.link.delete", "topology_link", id, before, null,
                ClientIp.of(http), TraceContext.traceId());
        publishChanged(before.siteId(), "link.deleted", Map.of("linkId", id), now);
        return ApiResponse.ok(null);
    }

    // ------------------------------------------------------------------
    // 内部方法
    // ------------------------------------------------------------------

    private void publishChanged(String siteId, String changeType, Map<String, Object> extra, long now) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("changeType", changeType);
        payload.put("siteId", siteId);
        payload.putAll(extra);
        events.publish(Event.of(Topics.TOPOLOGY_CHANGED, siteId, now, payload));
    }

    private void requireSiteExists(String siteId) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM site WHERE id = ? AND deleted_at IS NULL", Long.class, siteId);
        if (n == null || n == 0) {
            throw ApiException.notFound("站点不存在：" + siteId);
        }
    }

    private DeviceRef requireDevice(String deviceId) {
        List<DeviceRef> rows = jdbc.query("SELECT id, site_id FROM device WHERE id = ? AND deleted_at IS NULL",
                (rs, i) -> new DeviceRef(rs.getString(1), rs.getString(2)), deviceId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("设备不存在：" + deviceId);
        }
        return rows.get(0);
    }

    private void requireDeviceInSite(String deviceId, String siteId, String field) {
        List<DeviceRef> rows = jdbc.query("SELECT id, site_id FROM device WHERE id = ? AND deleted_at IS NULL",
                (rs, i) -> new DeviceRef(rs.getString(1), rs.getString(2)), deviceId);
        if (rows.isEmpty()) {
            throw ApiException.validation(field + " 对应的设备不存在：" + deviceId);
        }
        if (!rows.get(0).siteId().equals(siteId)) {
            throw ApiException.validation(field + " 对应的设备不属于该站点：" + deviceId);
        }
    }

    private TopologyLinkView requireLink(String id) {
        List<TopologyLinkView> rows = jdbc.query("SELECT " + LINK_COLS + " FROM topology_link WHERE id = ?",
                (rs, i) -> mapLink(rs), id);
        if (rows.isEmpty()) {
            throw ApiException.notFound("连线不存在：" + id);
        }
        return rows.get(0);
    }

    private TopologyNodeView nodeView(String deviceId) {
        List<TopologyNodeView> rows = jdbc.query(
                "SELECT d.id, d.name, d.mgmt_ip, d.category, d.vendor, d.model, d.ha_group_id, d.ha_role, d.last_status, "
                        + "n.x, n.y, n.layer, n.style, CASE WHEN n.id IS NULL THEN 0 ELSE 1 END AS positioned "
                        + "FROM device d LEFT JOIN topology_node n ON n.device_id = d.id WHERE d.id = ?",
                (rs, i) -> new TopologyNodeView(
                        rs.getString("id"), rs.getString("name"), rs.getString("mgmt_ip"), rs.getString("category"),
                        rs.getString("vendor"), rs.getString("model"), rs.getString("ha_group_id"), rs.getString("ha_role"),
                        rs.getString("last_status"), rs.getDouble("x"), rs.getDouble("y"), rs.getInt("layer"),
                        rs.getString("style"), rs.getInt("positioned") != 0),
                deviceId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("设备不存在：" + deviceId);
        }
        return rows.get(0);
    }

    private static double finiteCoordinate(Double value, String field) {
        if (value == null || !Double.isFinite(value) || Math.abs(value) > 1_000_000) {
            throw ApiException.validation(field + " 必须为有限数值（绝对值不超过 1000000）");
        }
        return value;
    }

    private static TopologyLinkView mapLink(ResultSet rs) throws SQLException {
        return new TopologyLinkView(rs.getString("id"), rs.getString("site_id"), rs.getString("src_device_id"),
                rs.getString("src_port"), rs.getString("dst_device_id"), rs.getString("dst_port"),
                rs.getString("discover_method"), rs.getString("status"), nullableLong(rs, "created_at"),
                nullableLong(rs, "updated_at"));
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long v = rs.getLong(column);
        return rs.wasNull() ? null : v;
    }

    private record DeviceRef(String id, String siteId) {
    }
}
