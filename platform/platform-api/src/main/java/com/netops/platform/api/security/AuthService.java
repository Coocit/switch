package com.netops.platform.api.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.netops.platform.core.common.ApiException;
import com.netops.platform.core.security.Hashing;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 认证服务：解析 {@code Authorization: Bearer} 令牌并构造 {@link AuthPrincipal}。
 *
 * <ul>
 *   <li>{@code nop_} 前缀为对外 API 令牌：库中只存 SHA-256，校验吊销与过期，按令牌 QPS 令牌桶限流；</li>
 *   <li>其余为登录会话 JWT：校验签名与有效期后，每次从数据库加载用户状态、角色权限与站点范围。</li>
 * </ul>
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);
    public static final String API_TOKEN_PREFIX = "nop_";
    public static final String AUTH_TYPE_JWT = "jwt";
    public static final String AUTH_TYPE_API_TOKEN = "api_token";
    private static final long LAST_USED_TOUCH_INTERVAL_MS = 1000L;

    private final JdbcTemplate jdbc;
    private final JwtService jwtService;
    private final ObjectMapper mapper;
    private final TokenBucketRateLimiter rateLimiter;
    private final Clock clock;

    public AuthService(JdbcTemplate jdbc, JwtService jwtService, ObjectMapper mapper,
                       TokenBucketRateLimiter rateLimiter, Clock clock) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.jwtService = Objects.requireNonNull(jwtService, "jwtService");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * 认证访问令牌。
     *
     * @param bearerToken     去掉 "Bearer " 前缀后的令牌
     * @param enforceRateLimit 是否对 API 令牌执行限流（WebSocket 握手不限流）
     * @throws ApiException 401 NOP-2001 / NOP-2002，或 429 NOP-4001
     */
    public AuthPrincipal authenticate(String bearerToken, boolean enforceRateLimit) {
        if (bearerToken == null || bearerToken.isBlank()) {
            throw ApiException.unauthenticated("未登录或缺少访问令牌");
        }
        String token = bearerToken.trim();
        if (token.startsWith(API_TOKEN_PREFIX)) {
            return authenticateApiToken(token, enforceRateLimit);
        }
        return authenticateJwt(token);
    }

    private AuthPrincipal authenticateJwt(String token) {
        JwtService.JwtClaims claims = jwtService.parse(token)
                .orElseThrow(() -> ApiException.tokenInvalid("访问令牌无效或已过期"));
        AuthPrincipal principal = loadUser(claims.userId());
        if (principal == null) {
            throw ApiException.tokenInvalid("用户不存在或已停用");
        }
        return principal;
    }

    /** 从数据库加载启用用户及其角色权限、站点范围；用户不存在或已停用时返回 null。 */
    public AuthPrincipal loadUser(String userId) {
        if (userId == null || userId.isBlank()) {
            return null;
        }
        List<UserRow> rows = jdbc.query(
                "SELECT u.id, u.username, u.display_name, u.role_code, u.status, r.name AS role_name, r.permissions "
                        + "FROM sys_user u JOIN sys_role r ON r.code = u.role_code WHERE u.id = ?",
                (rs, i) -> new UserRow(rs.getString("id"), rs.getString("username"), rs.getString("display_name"),
                        rs.getString("role_code"), rs.getString("status"), rs.getString("role_name"), rs.getString("permissions")),
                userId);
        if (rows.isEmpty() || !"active".equalsIgnoreCase(rows.get(0).status())) {
            return null;
        }
        UserRow u = rows.get(0);
        Set<String> permissions = parseStringSet(u.permissions());
        Set<String> siteIds = new LinkedHashSet<>(jdbc.query(
                "SELECT site_id FROM sys_user_site WHERE user_id = ?", (rs, i) -> rs.getString(1), userId));
        // 全局角色（系统管理员）默认可访问全部站点（见 05 详细设计 7 节）
        boolean allSites = "admin".equals(u.roleCode());
        return new AuthPrincipal(u.id(), u.username(), u.displayName(), u.roleCode(), u.roleName(),
                permissions, siteIds, allSites, null, AUTH_TYPE_JWT);
    }

    private AuthPrincipal authenticateApiToken(String token, boolean enforceRateLimit) {
        String hash = Hashing.sha256Hex(token);
        List<TokenRow> rows = jdbc.query(
                "SELECT id, name, token_hash, scopes, qps_limit, expires_at, revoked_at, last_used_at FROM api_token WHERE token_hash = ?",
                (rs, i) -> new TokenRow(rs.getString("id"), rs.getString("name"), rs.getString("token_hash"),
                        rs.getString("scopes"), rs.getInt("qps_limit"), nullableLong(rs, "expires_at"),
                        nullableLong(rs, "revoked_at"), nullableLong(rs, "last_used_at")),
                hash);
        if (rows.isEmpty() || !Hashing.constantTimeEquals(hash, rows.get(0).tokenHash())) {
            throw ApiException.tokenInvalid("API 令牌无效或已吊销");
        }
        TokenRow row = rows.get(0);
        long now = clock.millis();
        if (row.revokedAt() != null) {
            throw ApiException.tokenInvalid("API 令牌已吊销");
        }
        if (row.expiresAt() != null && row.expiresAt() <= now) {
            throw ApiException.tokenInvalid("API 令牌已过期");
        }
        if (enforceRateLimit) {
            long retryAfter = rateLimiter.acquire(row.id(), row.qpsLimit());
            if (retryAfter > 0) {
                throw ApiException.rateLimited("请求过于频繁，已触发限流", (int) Math.min(retryAfter, 3600L));
            }
        }
        if (row.lastUsedAt() == null || now - row.lastUsedAt() >= LAST_USED_TOUCH_INTERVAL_MS) {
            jdbc.update("UPDATE api_token SET last_used_at = ? WHERE id = ?", now, row.id());
        }
        Set<String> scopes = new LinkedHashSet<>(parseStringSet(row.scopes()));
        return new AuthPrincipal(null, "token:" + row.name(), row.name(), AUTH_TYPE_API_TOKEN, "API 令牌",
                scopes, Set.of(), true, row.id(), AUTH_TYPE_API_TOKEN);
    }

    private Set<String> parseStringSet(String json) {
        if (json == null || json.isBlank()) {
            return new LinkedHashSet<>();
        }
        try {
            String[] arr = mapper.readValue(json, String[].class);
            return new LinkedHashSet<>(Arrays.asList(arr));
        } catch (Exception e) {
            log.warn("权限/范围 JSON 解析失败，按空集合处理：{}", e.toString());
            return new LinkedHashSet<>();
        }
    }

    public Optional<AuthPrincipal> findPrincipal(String bearerToken, boolean enforceRateLimit) {
        try {
            return Optional.of(authenticate(bearerToken, enforceRateLimit));
        } catch (ApiException e) {
            return Optional.empty();
        }
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long v = rs.getLong(column);
        return rs.wasNull() ? null : v;
    }

    private record UserRow(String id, String username, String displayName, String roleCode, String status,
                           String roleName, String permissions) {
    }

    private record TokenRow(String id, String name, String tokenHash, String scopes, int qpsLimit,
                            Long expiresAt, Long revokedAt, Long lastUsedAt) {
    }
}
