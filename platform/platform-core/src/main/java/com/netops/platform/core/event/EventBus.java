package com.netops.platform.core.event;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 进程内事件总线：领域服务发布事件，WebSocket 推送、审计、任务等订阅者消费。
 *
 * <p>特性：同步按订阅顺序投递；单个订阅者抛出异常只记录日志，不影响其它订阅者与发布方；
 * 支持按主题订阅与通配订阅（{@link Topics#ALL}）。本类不承担跨进程或持久化职责。
 */
@Component
public class EventBus {

    private static final Logger log = LoggerFactory.getLogger(EventBus.class);

    private final CopyOnWriteArrayList<Subscriber> subscribers = new CopyOnWriteArrayList<>();

    /** 订阅指定主题（或 {@link Topics#ALL}），返回可关闭的订阅句柄；关闭后不再接收事件，可重复关闭。 */
    public Subscription subscribe(String topic, Consumer<Event> listener) {
        Objects.requireNonNull(topic, "topic");
        Objects.requireNonNull(listener, "listener");
        Subscriber subscriber = new Subscriber(topic, listener);
        subscribers.add(subscriber);
        return new Subscription(subscriber);
    }

    /** 同步投递给所有匹配的订阅者。 */
    public void publish(Event event) {
        Objects.requireNonNull(event, "event");
        for (Subscriber s : List.copyOf(subscribers)) {
            if (!s.active) {
                continue;
            }
            if (!Topics.ALL.equals(s.topic) && !s.topic.equals(event.topic())) {
                continue;
            }
            try {
                s.listener.accept(event);
            } catch (RuntimeException e) {
                log.warn("事件订阅者处理失败，topic={}，已隔离：{}", event.topic(), e.toString());
            }
        }
    }

    /** 当前活跃订阅数（用于测试与自检）。 */
    public int subscriberCount() {
        return (int) subscribers.stream().filter(s -> s.active).count();
    }

    private static final class Subscriber {
        private final String topic;
        private final Consumer<Event> listener;
        private volatile boolean active = true;

        private Subscriber(String topic, Consumer<Event> listener) {
            this.topic = topic;
            this.listener = listener;
        }
    }

    /** 订阅句柄。 */
    public final class Subscription implements AutoCloseable {
        private final Subscriber subscriber;

        private Subscription(Subscriber subscriber) {
            this.subscriber = subscriber;
        }

        @Override
        public void close() {
            subscriber.active = false;
            subscribers.remove(subscriber);
        }
    }
}
