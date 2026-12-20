package com.netops.platform.api.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class TokenBucketRateLimiterTest {

    private static final long MS = 1_000_000L;

    @Test
    void allowsBurstThenLimitsAndRefillsOverTime() {
        AtomicLong nano = new AtomicLong(0);
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(nano::get);

        // 容量与速率均为 2：前两次放行，第三次被限流
        assertEquals(0L, limiter.acquire("t-1", 2));
        assertEquals(0L, limiter.acquire("t-1", 2));
        assertTrue(limiter.acquire("t-1", 2) > 0);
        assertEquals(1L, limiter.acquire("t-1", 2)); // 缺 1 个令牌，按 2/s 补充约需 0.5 秒，向上取整 1 秒

        // 0.5 秒后补充 1 个令牌
        nano.addAndGet(500 * MS);
        assertEquals(0L, limiter.acquire("t-1", 2));
        assertTrue(limiter.acquire("t-1", 2) > 0);

        // 1 秒后桶重新装满（上限 2），连续两次放行，第三次再次限流
        nano.addAndGet(1000 * MS);
        assertEquals(0L, limiter.acquire("t-1", 2));
        assertEquals(0L, limiter.acquire("t-1", 2));
        assertTrue(limiter.acquire("t-1", 2) > 0);
    }

    @Test
    void bucketsAreIsolatedPerKey() {
        AtomicLong nano = new AtomicLong(0);
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(nano::get);
        assertEquals(0L, limiter.acquire("t-1", 1));
        assertTrue(limiter.acquire("t-1", 1) > 0);
        // 另一个令牌不受影响
        assertEquals(0L, limiter.acquire("t-2", 1));
    }

    @Test
    void nonPositiveQpsIsTreatedAsOneAndResetClearsBuckets() {
        AtomicLong nano = new AtomicLong(0);
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(nano::get);
        assertEquals(0L, limiter.acquire("t-1", 0));
        assertTrue(limiter.acquire("t-1", 0) > 0);
        limiter.reset();
        assertEquals(0L, limiter.acquire("t-1", 0));

        // 高 QPS：桶容量等于 QPS，突发 1000 次放行后第 1001 次被限流；不足 1 秒也按 1 秒返回
        for (int i = 0; i < 1000; i++) {
            assertEquals(0L, limiter.acquire("t-3", 1000));
        }
        assertEquals(1L, limiter.acquire("t-3", 1000));
        // 等待 0.5 毫秒只补齐 0.5 个令牌，仍返回 1 秒
        nano.addAndGet(MS / 2);
        assertEquals(1L, limiter.acquire("t-3", 1000));
        // 等待 1 秒补齐 1 个令牌后放行
        nano.addAndGet(1000 * MS);
        assertEquals(0L, limiter.acquire("t-3", 1000));
    }
}
