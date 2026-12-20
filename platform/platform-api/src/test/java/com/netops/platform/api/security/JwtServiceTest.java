package com.netops.platform.api.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class JwtServiceTest {

    private static final long T0 = 1_800_000_000_000L;
    private static final long TTL = 3_600_000L;

    private static String keyBase64(int bytes) {
        byte[] raw = new byte[bytes];
        for (int i = 0; i < bytes; i++) {
            raw[i] = (byte) (i * 7 + 1);
        }
        return Base64.getEncoder().encodeToString(raw);
    }

    private static AuthPrincipal user(String id) {
        return new AuthPrincipal(id, "alice", "爱丽丝", "operator", "运维人员", Set.of("device:read"), Set.of("s-1"),
                false, null, AuthService.AUTH_TYPE_JWT);
    }

    /** 可手动推进的测试时钟。 */
    private static final class MutableClock extends Clock {
        private final AtomicLong millis = new AtomicLong(T0);

        void advance(long ms) {
            millis.addAndGet(ms);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }
    }

    @Test
    void issuesAndParsesToken() {
        MutableClock clock = new MutableClock();
        JwtService jwt = new JwtService(keyBase64(32), TTL, clock);
        assertEquals(TTL, jwt.ttlMs());

        AuthPrincipal principal = user("u-1");
        JwtService.IssuedToken issued = jwt.issue(principal, clock.millis());
        assertEquals(T0 + TTL, issued.expiresAt());
        assertTrue(issued.token().contains("."));
        // 令牌中不包含用户名之外的敏感信息，且能正确解析
        JwtService.JwtClaims claims = jwt.parse(issued.token()).orElseThrow();
        assertEquals("u-1", claims.userId());
        assertEquals("alice", claims.username());
        assertEquals("operator", claims.roleCode());
        // 同一用户不同时刻签发结果不同（iat/exp 不同）
        assertNotEquals(issued.token(), jwt.issue(principal, clock.millis() + 1000L).token());
    }

    @Test
    void rejectsExpiredTamperedAndForeignTokens() {
        MutableClock clock = new MutableClock();
        JwtService jwt = new JwtService(keyBase64(32), TTL, clock);
        String token = jwt.issue(user("u-1"), clock.millis()).token();

        // 有效期内可解析
        clock.advance(TTL - 1);
        assertTrue(jwt.parse(token).isPresent());
        // 过期后拒绝
        clock.advance(2);
        assertTrue(jwt.parse(token).isEmpty());

        // 篡改载荷或签名
        String[] parts = token.split("\\.");
        String tamperedPayload = parts[0] + "." + parts[1].substring(0, parts[1].length() - 2) + "AA." + parts[2];
        assertTrue(jwt.parse(tamperedPayload).isEmpty());
        String tamperedSignature = parts[0] + "." + parts[1] + "." + parts[2].substring(0, parts[2].length() - 2) + "zz";
        assertTrue(jwt.parse(tamperedSignature).isEmpty());
        // 其它密钥签发的令牌无效
        JwtService other = new JwtService(keyBase64(48), TTL, clock);
        assertTrue(other.parse(token).isEmpty());
        // 非 JWT 文本
        assertTrue(jwt.parse("not-a-jwt").isEmpty());
        assertTrue(jwt.parse("").isEmpty());
        assertTrue(jwt.parse(null).isEmpty());
    }

    @Test
    void validatesKeyTtlAndSubject() {
        assertThrows(IllegalArgumentException.class, () -> new JwtService("", TTL));
        assertThrows(IllegalArgumentException.class, () -> new JwtService("不是Base64!", TTL));
        // 少于 32 字节的密钥强度不足
        assertThrows(IllegalArgumentException.class, () -> new JwtService(keyBase64(16), TTL));
        assertThrows(IllegalArgumentException.class, () -> new JwtService(keyBase64(32), 0));

        JwtService jwt = new JwtService(keyBase64(32), TTL);
        AuthPrincipal apiToken = new AuthPrincipal(null, "token:ci", "ci", "api_token", "API 令牌", Set.of(), Set.of(),
                true, "t-1", AuthService.AUTH_TYPE_API_TOKEN);
        assertThrows(IllegalArgumentException.class, () -> jwt.issue(apiToken, T0));
    }
}
