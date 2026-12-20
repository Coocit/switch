package com.netops.platform.api.ws;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.netops.platform.api.security.Permissions;
import com.netops.platform.core.event.Event;
import com.netops.platform.core.event.EventBus;
import com.netops.platform.core.event.Topics;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

/**
 * WebSocket 事件推送：连接 {@code /ws?token=<jwt 或 nop_ 令牌>}，握手通过后订阅事件总线全部主题，
 * 按会话的站点范围与权限过滤后以 {@code { topic, siteId, at, payload }} 推送（见 06 接口设计 2.6 节）。
 *
 * <p>每个会话用 {@link ConcurrentWebSocketSessionDecorator} 包装，避免多线程并发发送冲突并限制发送缓冲。
 */
@Component
public class EventWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(EventWebSocketHandler.class);
    public static final String ATTR_PRINCIPAL = "wsPrincipal";
    private static final int SEND_TIME_LIMIT_MS = 5000;
    private static final int BUFFER_SIZE_LIMIT_BYTES = 512 * 1024;

    private final ObjectMapper mapper;
    private final Map<String, Client> clients = new ConcurrentHashMap<>();

    public EventWebSocketHandler(ObjectMapper mapper, EventBus eventBus) {
        this.mapper = mapper;
        eventBus.subscribe(Topics.ALL, this::onEvent);
    }

    /** 握手阶段放入会话属性的最小身份信息。 */
    public record WsPrincipal(String username, boolean allSites, Set<String> siteIds, Set<String> permissions) {
    }

    private record Client(WebSocketSession session, WsPrincipal principal) {
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        Object attr = session.getAttributes().get(ATTR_PRINCIPAL);
        if (!(attr instanceof WsPrincipal principal)) {
            session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }
        WebSocketSession decorated = new ConcurrentWebSocketSessionDecorator(session, SEND_TIME_LIMIT_MS, BUFFER_SIZE_LIMIT_BYTES);
        clients.put(session.getId(), new Client(decorated, principal));
        log.debug("WebSocket 已连接：sessionId={}，user={}", session.getId(), principal.username());
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        clients.remove(session.getId());
        log.debug("WebSocket 已断开：sessionId={}，status={}", session.getId(), status);
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        clients.remove(session.getId());
        log.debug("WebSocket 传输异常：sessionId={}，原因={}", session.getId(), exception.toString());
    }

    /** 当前在线连接数（测试与自检用）。 */
    public int connectionCount() {
        return clients.size();
    }

    private void onEvent(Event event) {
        if (clients.isEmpty()) {
            return;
        }
        String json;
        try {
            json = mapper.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            log.warn("事件序列化失败，已跳过：topic={}，原因={}", event.topic(), e.toString());
            return;
        }
        TextMessage message = new TextMessage(json);
        for (Client client : clients.values()) {
            if (!canReceive(client.principal(), event)) {
                continue;
            }
            try {
                if (client.session().isOpen()) {
                    client.session().sendMessage(message);
                }
            } catch (IOException | RuntimeException e) {
                log.debug("WebSocket 推送失败，已忽略：sessionId={}，原因={}", client.session().getId(), e.toString());
            }
        }
    }

    /** 站点范围与主题权限双重过滤。 */
    static boolean canReceive(WsPrincipal principal, Event event) {
        if (event.siteId() != null && !principal.allSites() && (principal.siteIds() == null || !principal.siteIds().contains(event.siteId()))) {
            return false;
        }
        return switch (event.topic()) {
            case Topics.DEVICE_STATUS -> principal.permissions() != null && principal.permissions().contains(Permissions.DEVICE_READ);
            case Topics.TOPOLOGY_CHANGED -> principal.permissions() != null && principal.permissions().contains(Permissions.TOPOLOGY_READ);
            case Topics.ALARM_RAISED, Topics.ALARM_RECOVERED -> principal.permissions() != null && principal.permissions().contains(Permissions.ALARM_READ);
            default -> true;
        };
    }
}
