package com.netops.platform.api.auth;

import com.netops.platform.api.common.ApiResponse;
import com.netops.platform.api.common.ClientIp;
import com.netops.platform.api.common.TraceContext;
import com.netops.platform.api.common.Validate;
import com.netops.platform.api.security.AuthContext;
import com.netops.platform.api.security.AuthPrincipal;
import com.netops.platform.api.security.AuthService;
import com.netops.platform.api.security.JwtService;
import com.netops.platform.api.security.LoginIpService;
import com.netops.platform.core.audit.AuditService;
import com.netops.platform.core.common.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 认证接口：登录（用户名 + 密码，校验登录 IP 名单）、退出、当前用户信息。
 * 登录成功返回 JWT（默认 8 小时有效）；密码错误、用户不存在统一提示，不泄露账号是否存在。
 */
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final JdbcTemplate jdbc;
    private final PasswordEncoder encoder;
    private final JwtService jwtService;
    private final LoginIpService loginIpService;
    private final AuthService authService;
    private final AuditService audit;
    private final Clock clock;

    public AuthController(JdbcTemplate jdbc, PasswordEncoder encoder, JwtService jwtService,
                          LoginIpService loginIpService, AuthService authService, AuditService audit, Clock clock) {
        this.jdbc = jdbc;
        this.encoder = encoder;
        this.jwtService = jwtService;
        this.loginIpService = loginIpService;
        this.authService = authService;
        this.audit = audit;
        this.clock = clock;
    }

    /** 当前用户视图（不含任何凭据）。 */
    public record UserView(String id, String username, String displayName, String roleCode, String roleName,
                           List<String> permissions, List<String> siteIds, boolean allSites, String authType) {
        public static UserView of(AuthPrincipal p) {
            return new UserView(p.userId(), p.username(), p.displayName(), p.roleCode(), p.roleName(),
                    List.copyOf(p.permissions()), List.copyOf(p.siteIds()), p.allSites(), p.authType());
        }
    }

    public record LoginRequest(String username, String password) {
    }

    public record LoginResponse(String token, String tokenType, long expiresAt, UserView user) {
    }

    @PostMapping("/login")
    public ApiResponse<LoginResponse> login(@RequestBody(required = false) LoginRequest request, HttpServletRequest http) {
        if (request == null) {
            throw ApiException.validation("请求体不能为空");
        }
        String username = Validate.text(request.username(), "username", 64);
        if (request.password() == null || request.password().isEmpty()) {
            throw ApiException.validation("password 不能为空");
        }
        if (request.password().length() > 200) {
            throw ApiException.validation("password 长度超出限制");
        }
        String ip = ClientIp.of(http);
        String traceId = TraceContext.traceId();

        List<UserRow> rows = jdbc.query("SELECT id, password_hash, status FROM sys_user WHERE username = ?",
                (rs, i) -> new UserRow(rs.getString(1), rs.getString(2), rs.getString(3)), username);
        if (rows.isEmpty()) {
            audit.record(null, null, "auth.login.failed", "user", username, null,
                    Map.of("reason", "unknown_user"), ip, traceId);
            throw ApiException.unauthenticated("用户名或密码错误");
        }
        UserRow user = rows.get(0);
        if (!"active".equalsIgnoreCase(user.status())) {
            audit.record(null, user.id(), "auth.login.failed", "user", user.id(), null,
                    Map.of("reason", "disabled"), ip, traceId);
            throw ApiException.forbidden("账号已停用");
        }
        if (!loginIpService.isAllowed(user.id(), ip)) {
            audit.record(null, user.id(), "auth.login.failed", "user", user.id(), null,
                    Map.of("reason", "ip_not_allowed", "ip", String.valueOf(ip)), ip, traceId);
            throw ApiException.ipNotAllowed("当前 IP 不在登录白名单内");
        }
        if (!encoder.matches(request.password(), user.passwordHash())) {
            audit.record(null, user.id(), "auth.login.failed", "user", user.id(), null,
                    Map.of("reason", "bad_credentials"), ip, traceId);
            throw ApiException.unauthenticated("用户名或密码错误");
        }

        long now = clock.millis();
        jdbc.update("UPDATE sys_user SET last_login_at = ?, last_login_ip = ? WHERE id = ?", now, ip, user.id());
        AuthPrincipal principal = authService.loadUser(user.id());
        if (principal == null) {
            throw ApiException.unauthenticated("用户不存在或已停用");
        }
        JwtService.IssuedToken issued = jwtService.issue(principal, now);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("username", username);
        after.put("ip", ip);
        audit.record(null, principal.userId(), "auth.login", "user", principal.userId(), null, after, ip, traceId);
        return ApiResponse.ok(new LoginResponse(issued.token(), "Bearer", issued.expiresAt(), UserView.of(principal)));
    }

    @PostMapping("/logout")
    public ApiResponse<Void> logout(HttpServletRequest http) {
        AuthPrincipal principal = AuthContext.require();
        audit.record(null, principal.actorId(), "auth.logout", "user", principal.userId(), null, null,
                ClientIp.of(http), TraceContext.traceId());
        return ApiResponse.ok(null);
    }

    @GetMapping("/me")
    public ApiResponse<UserView> me() {
        return ApiResponse.ok(UserView.of(AuthContext.require()));
    }

    private record UserRow(String id, String passwordHash, String status) {
    }
}
