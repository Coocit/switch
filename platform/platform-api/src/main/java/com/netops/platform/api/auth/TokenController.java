package com.netops.platform.api.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import com.netops.platform.core.security.Hashing;
import jakarta.servlet.http.HttpServletRequest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 对外 API 令牌管理（需 token:manage 权限）。
 * 令牌明文（{@code nop_} 前缀）只在创建响应中返回一次，库中只存 SHA-256 摘要；列表与审计均不包含明文。
 */
@RestController
@RequestMapping("/api/v1/tokens")
public class TokenController {

    private static final String COLS = "id, name, scopes, qps_limit, expires_at, revoked_at, last_used_at, created_at, created_by";

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final AuditService audit;
    private final Clock clock;

    public TokenController(JdbcTemplate jdbc, ObjectMapper mapper, AuditService audit, Clock clock) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.audit = audit;
        this.clock = clock;
    }

    public record TokenView(String id, String name, List<String> scopes, int qpsLimit, Long expiresAt,
                            Long revokedAt, Long lastUsedAt, long createdAt, String createdBy) {
    }

    public record CreatedTokenView(String id, String name, String token, List<String> scopes, int qpsLimit,
                                   Long expiresAt, long createdAt) {
    }

    public record CreateTokenRequest(String name, List<String> scopes, Integer qpsLimit, Long expiresAt) {
    }

    @GetMapping
    public ApiResponse<PageResult<TokenView>> list(@RequestParam(required = false) Integer page,
                                                    @RequestParam(required = false) Integer size) {
        AuthContext.requirePermission(Permissions.TOKEN_MANAGE);
        int p = Validate.page(page);
        int s = Validate.size(size);
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM api_token", Long.class);
        List<TokenView> items = jdbc.query("SELECT " + COLS + " FROM api_token ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?",
                (rs, i) -> map(rs), s, (long) (p - 1) * s);
        return ApiResponse.ok(new PageResult<>(items, total == null ? 0 : total, p, s));
    }

    @PostMapping
    public ApiResponse<CreatedTokenView> create(@RequestBody(required = false) CreateTokenRequest request, HttpServletRequest http) {
        AuthPrincipal principal = AuthContext.requirePermission(Permissions.TOKEN_MANAGE);
        if (request == null) {
            throw ApiException.validation("请求体不能为空");
        }
        String name = Validate.text(request.name(), "name", 100);
        List<String> scopes = Permissions.normalizeTokenScopes(request.scopes());
        int qpsLimit = Validate.intRange(request.qpsLimit(), "qpsLimit", 1, 10_000, 10);
        long now = clock.millis();
        if (request.expiresAt() != null && request.expiresAt() <= now) {
            throw ApiException.validation("expiresAt 必须晚于当前时间");
        }
        String id = Ids.newId(Ids.TOKEN);
        String plaintext = Hashing.randomToken("nop");
        String scopesJson = toJson(scopes);
        jdbc.update("INSERT INTO api_token (id, name, token_hash, scopes, qps_limit, expires_at, created_at, created_by) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                id, name, Hashing.sha256Hex(plaintext), scopesJson, qpsLimit, request.expiresAt(), now, principal.actorId());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("name", name);
        after.put("scopes", scopes);
        after.put("qpsLimit", qpsLimit);
        after.put("expiresAt", request.expiresAt());
        audit.record(null, principal.actorId(), "token.create", "api_token", id, null, after,
                ClientIp.of(http), TraceContext.traceId());
        return ApiResponse.ok(new CreatedTokenView(id, name, plaintext, scopes, qpsLimit, request.expiresAt(), now));
    }

    @DeleteMapping("/{id}")
    public ApiResponse<TokenView> revoke(@PathVariable String id, HttpServletRequest http) {
        AuthPrincipal principal = AuthContext.requirePermission(Permissions.TOKEN_MANAGE);
        List<TokenView> rows = jdbc.query("SELECT " + COLS + " FROM api_token WHERE id = ?", (rs, i) -> map(rs), id);
        if (rows.isEmpty()) {
            throw ApiException.notFound("令牌不存在：" + id);
        }
        TokenView before = rows.get(0);
        if (before.revokedAt() == null) {
            jdbc.update("UPDATE api_token SET revoked_at = ? WHERE id = ? AND revoked_at IS NULL", clock.millis(), id);
            audit.record(null, principal.actorId(), "token.revoke", "api_token", id,
                    Map.of("revokedAt", "null"), Map.of("revokedAt", String.valueOf(clock.millis())),
                    ClientIp.of(http), TraceContext.traceId());
        }
        TokenView after = jdbc.query("SELECT " + COLS + " FROM api_token WHERE id = ?", (rs, i) -> map(rs), id).get(0);
        return ApiResponse.ok(after);
    }

    private TokenView map(ResultSet rs) throws SQLException {
        return new TokenView(
                rs.getString("id"),
                rs.getString("name"),
                parseScopes(rs.getString("scopes")),
                rs.getInt("qps_limit"),
                nullableLong(rs, "expires_at"),
                nullableLong(rs, "revoked_at"),
                nullableLong(rs, "last_used_at"),
                rs.getLong("created_at"),
                rs.getString("created_by"));
    }

    private List<String> parseScopes(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return List.of(mapper.readValue(json, String[].class));
        } catch (Exception e) {
            return List.of();
        }
    }

    private String toJson(List<String> scopes) {
        try {
            return mapper.writeValueAsString(scopes.toArray(new String[0]));
        } catch (Exception e) {
            throw new IllegalStateException("令牌权限序列化失败", e);
        }
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long v = rs.getLong(column);
        return rs.wasNull() ? null : v;
    }

    @SuppressWarnings("unused")
    private static List<String> asList(String[] values) {
        return Arrays.asList(values);
    }
}
