package com.netops.platform.core.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class EventBusTest {

    @Test
    void deliversOnlyToMatchingTopicSubscribers() {
        EventBus bus = new EventBus();
        List<Event> alarms = new ArrayList<>();
        List<Event> devices = new ArrayList<>();
        bus.subscribe(Topics.ALARM_RAISED, alarms::add);
        bus.subscribe(Topics.DEVICE_STATUS, devices::add);

        Event e = Event.of(Topics.ALARM_RAISED, "s-01", 1730000000000L, Map.of("alarmId", "a-1"));
        bus.publish(e);

        assertEquals(List.of(e), alarms);
        assertTrue(devices.isEmpty());
    }

    @Test
    void wildcardSubscriberReceivesAllTopics() {
        EventBus bus = new EventBus();
        List<Event> all = new ArrayList<>();
        bus.subscribe(Topics.ALL, all::add);
        bus.publish(Event.of(Topics.DEVICE_STATUS, "s-01", 1L, Map.of()));
        bus.publish(Event.of(Topics.SITE_SLOT, "s-02", 2L, Map.of("slot", "TRADING")));
        assertEquals(2, all.size());
    }

    @Test
    void subscriptionCloseStopsDeliveryAndIsIdempotent() {
        EventBus bus = new EventBus();
        List<Event> received = new ArrayList<>();
        EventBus.Subscription sub = bus.subscribe(Topics.TASK_PROGRESS, received::add);
        assertEquals(1, bus.subscriberCount());

        bus.publish(Event.of(Topics.TASK_PROGRESS, null, 1L, Map.of("taskId", "tk-1")));
        sub.close();
        sub.close(); // 重复关闭无副作用
        bus.publish(Event.of(Topics.TASK_PROGRESS, null, 2L, Map.of("taskId", "tk-2")));

        assertEquals(1, received.size());
        assertEquals(0, bus.subscriberCount());
    }

    @Test
    void failingSubscriberIsIsolated() {
        EventBus bus = new EventBus();
        List<Event> after = new ArrayList<>();
        bus.subscribe(Topics.ALARM_RECOVERED, e -> {
            throw new IllegalStateException("订阅者内部错误");
        });
        bus.subscribe(Topics.ALARM_RECOVERED, after::add);

        bus.publish(Event.of(Topics.ALARM_RECOVERED, "s-01", 1L, Map.of("alarmId", "a-1")));
        assertEquals(1, after.size());
    }

    @Test
    void eventPayloadIsImmutableAndNullSafe() {
        Event e = new Event(Topics.DEVICE_STATUS, null, 5L, null);
        assertTrue(e.payload().isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> e.payload().put("k", "v"));
        assertThrows(NullPointerException.class, () -> Event.of(null, null, 0L, Map.of()));
        assertThrows(NullPointerException.class, () -> new EventBus().publish(null));
        assertThrows(NullPointerException.class, () -> new EventBus().subscribe(Topics.ALARM_RAISED, null));
    }
}
