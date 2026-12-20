package com.netops.platform.api.security;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.springframework.stereotype.Component;

/**
 * API 令牌限流器：按令牌 ID 维护令牌桶，容量与每秒补充速率均为令牌配置的 QPS。
 * 超出时返回需等待的秒数（用于 Retry-After 头）。
 */
@Component
public class TokenBucketRateLimiter {

    private static final int CLEANUP_THRESHOLD = 1024;
    private static final long IDLE_NANOS = 10L * 60 * 1_000_000_000L;

    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();
    private final LongSupplier nanoClock;

    public TokenBucketRateLimiter() {
        this(System::nanoTime);
    }

    public TokenBucketRateLimiter(LongSupplier nanoClock) {
        this.nanoClock = nanoClock;
    }

    /**
     * 尝试获取 1 个令牌。
     *
     * @return 0 表示放行；大于 0 表示被限流，值为建议的 Retry-After 秒数
     */
    public long acquire(String key, int qps) {
        int rate = Math.max(1, qps);
        long now = nanoClock.getAsLong();
        if (buckets.size() > CLEANUP_THRESHOLD) {
            buckets.entrySet().removeIf(e -> now - e.getValue().lastAccessNanos > IDLE_NANOS);
        }
        Bucket bucket = buckets.computeIfAbsent(key, k -> new Bucket(rate, now));
        return bucket.tryAcquire(rate, now);
    }

    /** 清空所有桶（测试用）。 */
    public void reset() {
        buckets.clear();
    }

    private static final class Bucket {
        private double tokens;
        private long lastRefillNanos;
        private volatile long lastAccessNanos;

        private Bucket(int capacity, long nowNanos) {
            this.tokens = capacity;
            this.lastRefillNanos = nowNanos;
            this.lastAccessNanos = nowNanos;
        }

        private synchronized long tryAcquire(int rate, long nowNanos) {
            lastAccessNanos = nowNanos;
            long elapsed = nowNanos - lastRefillNanos;
            if (elapsed > 0) {
                double refill = (elapsed / 1_000_000_000.0) * rate;
                tokens = Math.min(rate, tokens + refill);
                lastRefillNanos = nowNanos;
            }
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return 0L;
            }
            double missing = 1.0 - tokens;
            return Math.max(1L, (long) Math.ceil(missing / rate));
        }
    }
}
