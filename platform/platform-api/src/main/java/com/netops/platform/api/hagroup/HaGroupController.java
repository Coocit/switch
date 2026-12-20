package com.netops.platform.api.hagroup;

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
import com.netops.platform.core.common.PageResult;
import jakarta.servlet.http.HttpServletRequest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * HA 组管理：列表 / 新建 / 详情（成员、角色、切换事件）。
 *
 * <p>新建时可同时指定成员设备与主设备：主设备标记为 primary，其余成员标记为 secondary；
 * 未指定主设备时取首位成员为主设备。成员数按未删除设备实时统计。
 */
@RestController
@RequestMapping("/api/v1/ha-groups")
public class HaGroupController {

    private static final String GROUP_COLS = "id, site_id, name, vendor, primary_device_id, created_at, updated_at";

    private final JdbcTemplate jdbc;
    private final AuditService audit;
    private final Clock clock;

    public HaGroupController(JdbcTemplate jdbc, AuditService audit, Clock clock) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.clock = clock;
    }

    public record HaGroupRequest(String siteId, String name, String vendor, String primaryDeviceId,
                                 List<String> memberDeviceIds) {
    }

    public record HaMemberView(String id, String name, String mgmtIp, String model, String haRole, String lastStatus,
                               Long lastSeenAt, boolean critical) {
    }

    public record HaGroupView(String id, String siteId, String name, String vendor, String primaryDeviceId,
                              int memberCount, long createdAt, Long updatedAt, List<HaMemberView> members) {
    }

    public record HaRoleEventView(long id, String deviceId, String oldRole, String newRole, long at) {
    }

    public record HaGroupDetailView(String id, String siteId, String name, String vendor, String primaryDeviceId,
                                    int memberCount, long createdAt, Long updatedAt, List<HaMemberView> members,
                                    List<HaRoleEventView> roleEvents) {
    }

    @GetMapping
    public ApiResponse<PageResult<HaGroupView>> list(@RequestParam(required = false) String siteId,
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
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        List<Object> args = new ArrayList<>();
        if (allowed != null) {
            where.append(" AND site_id IN (").append(String.join(", ", Collections.nCopies(allowed.size(), "?"))).append(")");
            args.addAll(allowed);
        }
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM ha_group" + where, Long.class, args.toArray());
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(s);
        pageArgs.add((long) (p - 1) * s);
        List<GroupRow> rows = jdbc.query("SELECT " + GROUP_COLS + " FROM ha_group" + where + " ORDER BY site_id, name, id LIMIT ? OFFSET ?",
                (rs, i) -> mapGroup(rs), pageArgs.toArray());
        List<HaGroupView> items = new ArrayList<>(rows.size());
        for (GroupRow row : rows) {
            List<HaMemberView> members = members(row.id());
            items.add(new HaGroupView(row.id(), row.siteId(), row.name(), row.vendor(), row.primaryDeviceId(),
                    members.size(), row.createdAt(), row.updatedAt(), members));
        }
        return ApiResponse.ok(new PageResult<>(items, total == null ? 0 : total, p, s));
    }

    @PostMapping
    @Transactional
    public ApiResponse<HaGroupView> create(@RequestBody(required = false) HaGroupRequest request, HttpServletRequest http) {
        AuthPrincipal principal = AuthContext.requirePermission(Permissions.DEVICE_WRITE);
        if (request == null) {
            throw ApiException.validation("请求体不能为空");
        }
        String siteId = Validate.text(request.siteId(), "siteId", 64);
        Long siteCount = jdbc.queryForObject("SELECT COUNT(*) FROM site WHERE id = ? AND deleted_at IS NULL", Long.class, siteId);
        if (siteCount == null || siteCount == 0) {
            throw ApiException.notFound("站点不存在：" + siteId);
        }
        AuthContext.requireSite(siteId);
        String name = Validate.text(request.name(), "name", 100);
        String vendor = Validate.optional(request.vendor(), "vendor", 64);
        Set<String> members = new LinkedHashSet<>();
        if (request.memberDeviceIds() != null) {
            for (String m : request.memberDeviceIds()) {
                String id = Validate.text(m, "memberDeviceIds[]", 64);
                members.add(id);
            }
        }
        if (members.size() > 64) {
            throw ApiException.validation("单个 HA 组最多包含 64 台成员设备");
        }
        String primaryDeviceId = Validate.optional(request.primaryDeviceId(), "primaryDeviceId", 64);
        if (primaryDeviceId != null) {
            if (!members.contains(primaryDeviceId)) {
                throw ApiException.validation("primaryDeviceId 必须是成员设备之一");
            }
        } else if (!members.isEmpty()) {
            primaryDeviceId = members.iterator().next();
        }
        for (String memberId : members) {
            List<String> deviceSites = jdbc.query("SELECT site_id FROM device WHERE id = ? AND deleted_at IS NULL",
                    (rs, i) -> rs.getString(1), memberId);
            if (deviceSites.isEmpty()) {
                throw ApiException.validation("成员设备不存在：" + memberId);
            }
            if (!deviceSites.get(0).equals(siteId)) {
                throw ApiException.validation("成员设备不属于该站点：" + memberId);
            }
        }
        long now = clock.millis();
        String id = Ids.newId(Ids.HA_GROUP);
        jdbc.update("INSERT INTO ha_group (id, site_id, name, vendor, primary_device_id, member_count, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                id, siteId, name, vendor, primaryDeviceId, members.size(), now, now);
        for (String memberId : members) {
            String role = memberId.equals(primaryDeviceId) ? "primary" : "secondary";
            jdbc.update("UPDATE device SET ha_group_id = ?, ha_role = ?, updated_at = ?, updated_by = ? WHERE id = ?",
                    id, role, now, principal.actorId(), memberId);
        }
        refreshMemberCounts();
        HaGroupView after = view(requireGroup(id));
        audit.record(siteId, principal.actorId(), "ha_group.create", "ha_group", id, null, after,
                ClientIp.of(http), TraceContext.traceId());
        return ApiResponse.ok(after);
    }

    @GetMapping("/{id}")
    public ApiResponse<HaGroupDetailView> get(@PathVariable String id) {
        AuthContext.requirePermission(Permissions.DEVICE_READ);
        GroupRow row = requireGroup(id);
        AuthContext.requireSite(row.siteId());
        List<HaMemberView> members = members(id);
        List<HaRoleEventView> events = jdbc.query(
                "SELECT id, device_id, old_role, new_role, at FROM ha_role_event WHERE ha_group_id = ? ORDER BY at DESC, id DESC LIMIT 100",
                (rs, i) -> new HaRoleEventView(rs.getLong("id"), rs.getString("device_id"), rs.getString("old_role"),
                        rs.getString("new_role"), rs.getLong("at")),
                id);
        return ApiResponse.ok(new HaGroupDetailView(row.id(), row.siteId(), row.name(), row.vendor(), row.primaryDeviceId(),
                members.size(), row.createdAt(), row.updatedAt(), members, events));
    }

    private GroupRow requireGroup(String id) {
        List<GroupRow> rows = jdbc.query("SELECT " + GROUP_COLS + " FROM ha_group WHERE id = ?", (rs, i) -> mapGroup(rs), id);
        if (rows.isEmpty()) {
            throw ApiException.notFound("HA 组不存在：" + id);
        }
        return rows.get(0);
    }

    private HaGroupView view(GroupRow row) {
        List<HaMemberView> members = members(row.id());
        return new HaGroupView(row.id(), row.siteId(), row.name(), row.vendor(), row.primaryDeviceId(),
                members.size(), row.createdAt(), row.updatedAt(), members);
    }

    private List<HaMemberView> members(String groupId) {
        return jdbc.query("SELECT id, name, mgmt_ip, model, ha_role, last_status, last_seen_at, is_critical FROM device "
                        + "WHERE ha_group_id = ? AND deleted_at IS NULL "
                        + "ORDER BY CASE ha_role WHEN 'primary' THEN 0 WHEN 'secondary' THEN 1 ELSE 2 END, name, id",
                (rs, i) -> new HaMemberView(rs.getString("id"), rs.getString("name"), rs.getString("mgmt_ip"),
                        rs.getString("model"), rs.getString("ha_role"), rs.getString("last_status"),
                        nullableLong(rs, "last_seen_at"), rs.getInt("is_critical") != 0),
                groupId);
    }

    private void refreshMemberCounts() {
        jdbc.update("UPDATE ha_group SET member_count = (SELECT COUNT(*) FROM device d WHERE d.ha_group_id = ha_group.id AND d.deleted_at IS NULL)");
    }

    private static GroupRow mapGroup(ResultSet rs) throws SQLException {
        return new GroupRow(rs.getString("id"), rs.getString("site_id"), rs.getString("name"), rs.getString("vendor"),
                rs.getString("primary_device_id"), rs.getLong("created_at"), nullableLong(rs, "updated_at"));
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long v = rs.getLong(column);
        return rs.wasNull() ? null : v;
    }

    private record GroupRow(String id, String siteId, String name, String vendor, String primaryDeviceId,
                            long createdAt, Long updatedAt) {
    }
}
