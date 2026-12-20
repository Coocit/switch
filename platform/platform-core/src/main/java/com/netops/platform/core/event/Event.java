package com.netops.platform.core.event;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 平台内部事件，也是 WebSocket 推送消息的载荷模型：
 * {@code { "topic": "alarm.raised", "siteId": "...", "at": 1730000000000, "payload": { } }}。
 *
 * @param topic   主题（见 {@link Topics}）
 * @param siteId  所属站点；全局事件可为 null
 * @param at      事件时间（UTC 毫秒）
 * @param payload 载荷（不可变）
 */
public record Event(String topic, String siteId, long at, Map<String, Object> payload) {

    public Event {
        Objects.requireNonNull(topic, "topic");
        payload = payload == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(payload));
    }

    public static Event of(String topic, String siteId, long at, Map<String, Object> payload) {
        return new Event(topic, siteId, at, payload);
    }
}
