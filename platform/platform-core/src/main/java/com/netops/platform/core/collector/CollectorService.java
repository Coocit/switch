package com.netops.platform.core.collector;

import com.netops.platform.core.common.ApiException;
import com.netops.platform.core.common.Ids;
import com.netops.platform.core.common.PageResult;
import com.netops.platform.core.security.Hashing;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 采集器 / Agent 的注册、长期令牌认证、心跳与状态维护（{@code collector} / {@code collector_token} 表）。
 *
 * <p>注册流程：管理员在中心生成一次性注册令牌（只存 SHA-256）→ 采集器携站点编码与令牌调用注册接口 →
 * 令牌被消费（{@code used_at}）→ 中心签发长期采集器令牌（只存 SHA-256，明文仅返回一次）。
 */
@Service
public class CollectorService {

    private static final String COLS = "id, site_id, name, role, status, version, arch, last_heartbeat_at, capabilities, "
            + "queue_count, queue_bytes, clock_skew_ms, enrolled_at, revoked_at";

    private final JdbcTemplate jdbc;
    private final Clock clock;

    @Autowired
    public CollectorService(JdbcTemplate jdbc) {
        this(jdbc, Clock.systemUTC());
    }

    public CollectorService(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** 为站点生成一次性注册令牌（有效期 ttlMs，库中只存摘要，明文仅返回一次）。 */
    public EnrollToken createEnrollToken(String siteId, String createdBy, long ttlMs) {
        Long siteCount = jdbc.queryForObject("SELECT COUNT(*) FROM site WHERE id = ? AND deleted_at IS NULL", Long.class, siteId);
        if (siteCount == null || siteCount == 0) {
            throw ApiException.notFound("站点不存在：" + siteId);
        }
        long ttl = ttlMs <= 0 ? 24L * 3600 * 1000 : ttlMs;
        long now = clock.millis();
        String token = Hashing.randomToken("et");
        String id = Ids.newId(Ids.ENROLL);
        jdbc.update("INSERT INTO collector_token (id, site_id, token_hash, expires_at, created_at, created_by) VALUES (?, ?, ?, ?, ?, ?)",
                id, siteId, Hashing.sha256Hex(token), now + ttl, now, createdBy);
        return new EnrollToken(id, siteId, token, now + ttl);
    }

    /**
     * 采集器注册：校验站点编码与一次性令牌，消费令牌并签发长期令牌。
     *
     * @throws ApiException 令牌无效 / 已使用 / 已过期 / 与站点不匹配（均返回 401 NOP-2001，不区分原因细节以防枚举）
     */
    public RegisterResult register(String siteCode, String enrollToken, String role, String name, String version,
                                   String arch, String capabilitiesJson, String ip) {
        if (siteCode == null || siteCode.isBlank() || enrollToken == null || enrollToken.isBlank()) {
            throw ApiException.validation("缺少 siteCode 或 enrollToken");
        }
        String normalizedRole = role == null || role.isBlank() ? CollectorInfo.ROLE_COLLECTOR : role.trim();
        if (!CollectorInfo.ROLE_COLLECTOR.equals(normalizedRole) && !CollectorInfo.ROLE_AGENT.equals(normalizedRole)) {
            throw ApiException.validation("role 只能为 collector 或 agent");
        }
        List<String> siteIds = jdbc.query("SELECT id FROM site WHERE code = ? AND deleted_at IS NULL",
                (rs, i) -> rs.getString(1), siteCode.trim());
        if (siteIds.isEmpty()) {
            throw ApiException.unauthenticated("注册失败：站点或注册令牌无效");
        }
        String siteId = siteIds.get(0);
        long now = clock.millis();

        List<EnrollRow> tokens = jdbc.query(
                "SELECT id, site_id, expires_at, used_at FROM collector_token WHERE token_hash = ?",
                (rs, i) -> new EnrollRow(rs.getString(1), rs.getString(2), nullableLong(rs, 3), nullableLong(rs, 4)),
                Hashing.sha256Hex(enrollToken.trim()));
        if (tokens.isEmpty()) {
            throw ApiException.unauthenticated("注册失败：注册令牌无效或已使用");
        }
        EnrollRow row = tokens.get(0);
        if (!row.siteId().equals(siteId) || row.usedAt() != null || (row.expiresAt() != null && row.expiresAt() < now)) {
            throw ApiException.unauthenticated("注册失败：注册令牌无效或已使用");
        }
        int consumed = jdbc.update("UPDATE collector_token SET used_at = ? WHERE id = ? AND used_at IS NULL", now, row.id());
        if (consumed == 0) {
            throw ApiException.unauthenticated("注册失败：注册令牌无效或已使用");
        }

        String collectorId = Ids.newId(Ids.COLLECTOR);
        String collectorToken = Hashing.randomToken("ct");
        String collectorName = name == null || name.isBlank() ? normalizedRole + "-" + siteCode.trim() : name.trim();
        jdbc.update("INSERT INTO collector (id, site_id, name, role, status, version, arch, last_heartbeat_at, capabilities, "
                        + "queue_count, queue_bytes, enrolled_at, created_at, token_hash, last_ip) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 0, ?, ?, ?, ?)",
                collectorId, siteId, collectorName, normalizedRole, CollectorInfo.STATUS_ONLINE,
                trimToNull(version), trimToNull(arch), now, trimToNull(capabilitiesJson), now, now,
                Hashing.sha256Hex(collectorToken), trimToNull(ip));
        return new RegisterResult(collectorId, siteId, collectorToken);
    }

    /** 校验采集器长期令牌；成功返回采集器信息，失败返回空。 */
    public Optional<CollectorInfo> authenticate(String collectorId, String collectorToken) {
        if (collectorId == null || collectorId.isBlank() || collectorToken == null || collectorToken.isBlank()) {
            return Optional.empty();
        }
        List<String> hashes = jdbc.query("SELECT token_hash FROM collector WHERE id = ?",
                (rs, i) -> rs.getString(1), collectorId.trim());
        if (hashes.isEmpty() || hashes.get(0) == null) {
            return Optional.empty();
        }
        if (!Hashing.constantTimeEquals(Hashing.sha256Hex(collectorToken.trim()), hashes.get(0))) {
            return Optional.empty();
        }
        Optional<CollectorInfo> info = findById(collectorId.trim());
        return info.filter(c -> c.revokedAt() == null);
    }

    /**
     * 隧道站点的采集器记录：采集器不主动连中心，由中心隧道管理器代为登记与心跳。
     * 记录不带长期令牌（token_hash 为空），因此无法通过 /internal/v1 直连接口认证；已吊销的记录不复用，会新建一条。
     *
     * @return 采集器 ID
     */
    public String ensureTunnelCollector(String siteId, String name) {
        List<String> ids = jdbc.query("SELECT id FROM collector WHERE site_id = ? AND name = ? AND role = ? "
                        + "AND token_hash IS NULL AND revoked_at IS NULL ORDER BY created_at LIMIT 1",
                (rs, i) -> rs.getString(1), siteId, name, CollectorInfo.ROLE_COLLECTOR);
        if (!ids.isEmpty()) {
            return ids.get(0);
        }
        long now = clock.millis();
        String id = Ids.newId(Ids.COLLECTOR);
        jdbc.update("INSERT INTO collector (id, site_id, name, role, status, queue_count, queue_bytes, enrolled_at, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, 0, 0, ?, ?)",
                id, siteId, name, CollectorInfo.ROLE_COLLECTOR, CollectorInfo.STATUS_OFFLINE, now, now);
        return id;
    }

    /** 处理心跳：更新最近心跳时间、在线状态、版本、队列积压、时钟偏差与来源 IP。返回是否命中有效采集器。 */
    public boolean heartbeat(String collectorId, String version, String slot, int queueCount, long queueBytes,
                             Long clockSkewMs, String ip, long now) {
        int updated = jdbc.update("UPDATE collector SET last_heartbeat_at = ?, status = ?, "
                        + "version = COALESCE(?, version), queue_count = ?, queue_bytes = ?, "
                        + "clock_skew_ms = COALESCE(?, clock_skew_ms), last_ip = COALESCE(?, last_ip) "
                        + "WHERE id = ? AND revoked_at IS NULL",
                now, CollectorInfo.STATUS_ONLINE, trimToNull(version), Math.max(0, queueCount), Math.max(0, queueBytes),
                clockSkewMs, trimToNull(ip), collectorId);
        return updated > 0;
    }

    /** 将心跳超时的在线采集器标记为离线，返回影响条数。 */
    public int markStaleOffline(long now, long staleMs) {
        return jdbc.update("UPDATE collector SET status = ? WHERE status = ? AND revoked_at IS NULL "
                        + "AND (last_heartbeat_at IS NULL OR last_heartbeat_at < ?)",
                CollectorInfo.STATUS_OFFLINE, CollectorInfo.STATUS_ONLINE, now - Math.max(0, staleMs));
    }

    public Optional<CollectorInfo> findById(String collectorId) {
        List<CollectorInfo> rows = jdbc.query("SELECT " + COLS + " FROM collector WHERE id = ?", CollectorService::map, collectorId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public long countByStatus(String status) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM collector WHERE status = ? AND revoked_at IS NULL", Long.class, status);
        return n == null ? 0 : n;
    }

    /** 分页列出采集器；allowedSiteIds 为 null 表示不限制站点，空集合表示无可见数据。 */
    public PageResult<CollectorInfo> list(Collection<String> allowedSiteIds, int page, int size) {
        return list(allowedSiteIds, null, null, page, size);
    }

    /**
     * 分页列出采集器，可按站点与状态进一步过滤。
     *
     * @param allowedSiteIds 允许访问的站点集合；null 表示不限制，空集合表示无可见数据
     * @param siteId         站点 ID 过滤（可空）
     * @param status         状态过滤（online / offline，可空）
     */
    public PageResult<CollectorInfo> list(Collection<String> allowedSiteIds, String siteId, String status, int page, int size) {
        int p = Math.max(page, 1);
        int s = Math.min(Math.max(size, 1), 200);
        if (allowedSiteIds != null && allowedSiteIds.isEmpty()) {
            return new PageResult<>(List.of(), 0, p, s);
        }
        StringBuilder where = new StringBuilder(" WHERE 1 = 1");
        List<Object> args = new ArrayList<>();
        if (allowedSiteIds != null) {
            where.append(" AND site_id IN (").append(String.join(", ", Collections.nCopies(allowedSiteIds.size(), "?"))).append(")");
            args.addAll(allowedSiteIds);
        }
        if (siteId != null && !siteId.isBlank()) {
            where.append(" AND site_id = ?");
            args.add(siteId.trim());
        }
        if (status != null && !status.isBlank()) {
            where.append(" AND status = ?");
            args.add(status.trim());
        }
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM collector" + where, Long.class, args.toArray());
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(s);
        pageArgs.add((long) (p - 1) * s);
        List<CollectorInfo> items = jdbc.query("SELECT " + COLS + " FROM collector" + where
                + " ORDER BY site_id, name, id LIMIT ? OFFSET ?", CollectorService::map, pageArgs.toArray());
        return new PageResult<>(items, total == null ? 0 : total, p, s);
    }

    private static CollectorInfo map(ResultSet rs, int rowNum) throws SQLException {
        return new CollectorInfo(
                rs.getString("id"),
                rs.getString("site_id"),
                rs.getString("name"),
                rs.getString("role"),
                rs.getString("status"),
                rs.getString("version"),
                rs.getString("arch"),
                nullableLong(rs, "last_heartbeat_at"),
                rs.getString("capabilities"),
                rs.getInt("queue_count"),
                rs.getLong("queue_bytes"),
                nullableLong(rs, "clock_skew_ms"),
                nullableLong(rs, "enrolled_at"),
                nullableLong(rs, "revoked_at"));
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long v = rs.getLong(column);
        return rs.wasNull() ? null : v;
    }

    private static Long nullableLong(ResultSet rs, int columnIndex) throws SQLException {
        long v = rs.getLong(columnIndex);
        return rs.wasNull() ? null : v;
    }

    private static String trimToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private record EnrollRow(String id, String siteId, Long expiresAt, Long usedAt) {
    }

    /** 一次性注册令牌（明文仅创建时返回一次）。 */
    public record EnrollToken(String id, String siteId, String token, long expiresAt) {
    }

    /** 注册结果（长期令牌明文仅此处返回一次）。 */
    public record RegisterResult(String collectorId, String siteId, String collectorToken) {
    }
}
