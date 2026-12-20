package com.netops.platform.api.ws;

import com.netops.platform.api.security.AuthPrincipal;
import com.netops.platform.api.security.AuthService;
import com.netops.platform.core.common.ApiException;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * WebSocket 握手认证：从查询参数 {@code token} 读取 JWT 或 {@code nop_} API 令牌，
 * 认证失败直接以对应 HTTP 状态（401/403）拒绝握手，不建立连接。API 令牌在握手阶段不限流。
 */
@Component
public class WsAuthInterceptor implements HandshakeInterceptor {

    private static final Logger log = LoggerFactory.getLogger(WsAuthInterceptor.class);

    private final AuthService authService;

    public WsAuthInterceptor(AuthService authService) {
        this.authService = authService;
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler wsHandler,
                                   Map<String, Object> attributes) {
        String token = UriComponentsBuilder.fromUri(request.getURI()).build().getQueryParams().getFirst("token");
        try {
            AuthPrincipal principal = authService.authenticate(token, false);
            attributes.put(EventWebSocketHandler.ATTR_PRINCIPAL, new EventWebSocketHandler.WsPrincipal(
                    principal.username(), principal.allSites(), principal.siteIds(), principal.permissions()));
            return true;
        } catch (ApiException e) {
            response.setStatusCode(HttpStatus.valueOf(e.getHttpStatus()));
            log.debug("WebSocket 握手认证失败：status={}，code={}", e.getHttpStatus(), e.getCode());
            return false;
        }
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler wsHandler,
                               Exception exception) {
        // 无需处理
    }
}
