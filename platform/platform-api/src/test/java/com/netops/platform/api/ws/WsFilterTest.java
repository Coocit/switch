package com.netops.platform.api.ws;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.netops.platform.api.security.Permissions;
import com.netops.platform.core.event.Event;
import com.netops.platform.core.event.Topics;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class WsFilterTest {

    private static final EventWebSocketHandler.WsPrincipal READONLY_SITE1 = new EventWebSocketHandler.WsPrincipal(
            "viewer", false, Set.of("s-1"), Set.of(Permissions.DEVICE_READ, Permissions.TOPOLOGY_READ, Permissions.ALARM_READ));

    private static Event event(String topic, String siteId) {
        return Event.of(topic, siteId, 1000L, Map.of());
    }

    @Test
    void filtersBySiteScope() {
        assertTrue(EventWebSocketHandler.canReceive(READONLY_SITE1, event(Topics.DEVICE_STATUS, "s-1")));
        assertFalse(EventWebSocketHandler.canReceive(READONLY_SITE1, event(Topics.DEVICE_STATUS, "s-2")));
        assertFalse(EventWebSocketHandler.canReceive(READONLY_SITE1, event(Topics.ALARM_RAISED, "s-2")));
        // 全局事件（无站点）对已认证会话可见
        assertTrue(EventWebSocketHandler.canReceive(READONLY_SITE1, event(Topics.TASK_PROGRESS, null)));
    }

    @Test
    void filtersByTopicPermission() {
        EventWebSocketHandler.WsPrincipal alarmOnly = new EventWebSocketHandler.WsPrincipal(
                "alarm-viewer", true, Set.of(), Set.of(Permissions.ALARM_READ));
        assertTrue(EventWebSocketHandler.canReceive(alarmOnly, event(Topics.ALARM_RAISED, "s-1")));
        assertTrue(EventWebSocketHandler.canReceive(alarmOnly, event(Topics.ALARM_RECOVERED, "s-1")));
        assertFalse(EventWebSocketHandler.canReceive(alarmOnly, event(Topics.DEVICE_STATUS, "s-1")));
        assertFalse(EventWebSocketHandler.canReceive(alarmOnly, event(Topics.TOPOLOGY_CHANGED, "s-1")));
        // 档位与任务进度不要求额外权限
        assertTrue(EventWebSocketHandler.canReceive(alarmOnly, event(Topics.SITE_SLOT, "s-1")));
        assertTrue(EventWebSocketHandler.canReceive(alarmOnly, event(Topics.TASK_PROGRESS, "s-1")));

        EventWebSocketHandler.WsPrincipal noPerm = new EventWebSocketHandler.WsPrincipal("empty", true, Set.of(), Set.of());
        assertFalse(EventWebSocketHandler.canReceive(noPerm, event(Topics.ALARM_RAISED, "s-1")));
        assertFalse(EventWebSocketHandler.canReceive(noPerm, event(Topics.DEVICE_STATUS, "s-1")));
    }

    @Test
    void adminReceivesAllSites() {
        EventWebSocketHandler.WsPrincipal admin = new EventWebSocketHandler.WsPrincipal("admin", true, Set.of(),
                Permissions.ALL);
        assertTrue(EventWebSocketHandler.canReceive(admin, event(Topics.DEVICE_STATUS, "s-any")));
        assertTrue(EventWebSocketHandler.canReceive(admin, event(Topics.ALARM_RAISED, "s-any")));
        assertTrue(EventWebSocketHandler.canReceive(admin, event(Topics.TOPOLOGY_CHANGED, "s-any")));
    }
}
