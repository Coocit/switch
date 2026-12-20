package com.netops.platform.api.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.netops.platform.api.common.ApiResponse;
import com.netops.platform.api.common.TraceContext;
import com.netops.platform.core.common.ApiException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 认证过滤器：除公开路径外，所有请求必须携带 {@code Authorization: Bearer <jwt 或 nop_ 令牌>}。
 *
 * <p>公开路径：登录接口、健康检查、内部采集接口（自行以采集器令牌认证）、WebSocket 握手（自行以查询参数令牌认证）、
 * 接口文档，以及中心托管的前端静态资源与 SPA 路由（非 /api、/internal、/ws 路径）。
 * 认证失败直接写出统一错误响应（401 NOP-2001 / NOP-2002，429 NOP-4001 附 Retry-After）。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class AuthFilter extends OncePerRequestFilter {

    private static final Set<String> PUBLIC_EXACT = Set.of("/api/v1/auth/login", "/api/v1/health", "/ws", "/swagger-ui.html", "/error");
    private static final List<String> PUBLIC_PREFIXES = List.of("/internal/v1/", "/swagger-ui/", "/v3/api-docs");

    private final AuthService authService;
    private final ObjectMapper mapper;

    public AuthFilter(AuthService authService, ObjectMapper mapper) {
        this.authService = authService;
        this.mapper = mapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        String path = request.getRequestURI();
        if (path == null) {
            return false;
        }
        if (PUBLIC_EXACT.contains(path)) {
            return true;
        }
        for (String prefix : PUBLIC_PREFIXES) {
            if (path.startsWith(prefix)) {
                return true;
            }
        }
        // 前端静态资源与 SPA 路由（不属于 /api、/internal、/ws 等接口路径）不经过令牌认证；
        // Web 前端本身不含敏感数据，数据一律经受保护的 /api/v1 接口获取。
        return !path.startsWith("/api/") && !path.equals("/api") && !path.equals("/ws") && !path.startsWith("/ws/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try {
            AuthPrincipal principal = authService.authenticate(extractBearer(request), true);
            AuthContext.set(principal);
            request.setAttribute("authPrincipal", principal);
            chain.doFilter(request, response);
        } catch (ApiException e) {
            writeError(response, e);
        } finally {
            AuthContext.clear();
        }
    }

    static String extractBearer(HttpServletRequest request) {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header == null) {
            return null;
        }
        String value = header.trim();
        if (value.length() > 7 && value.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return value.substring(7).trim();
        }
        return null;
    }

    private void writeError(HttpServletResponse response, ApiException e) throws IOException {
        if (response.isCommitted()) {
            return;
        }
        response.setStatus(e.getHttpStatus());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        if (e.getRetryAfterSeconds() != null) {
            response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(e.getRetryAfterSeconds()));
        }
        String body = mapper.writeValueAsString(ApiResponse.error(e.getCode(), e.getMessage()));
        response.getWriter().write(body);
    }
}
