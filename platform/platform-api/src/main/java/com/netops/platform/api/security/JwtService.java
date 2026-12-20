package com.netops.platform.api.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.time.Clock;
import java.util.Base64;
import java.util.Date;
import java.util.Objects;
import java.util.Optional;
import javax.crypto.SecretKey;

/**
 * 登录会话令牌（JWT，HS256）。
 *
 * <p>签名密钥为 Base64 编码的 32 字节及以上随机数；载荷只包含用户 ID、用户名、角色与签发/过期时间，
 * 权限与站点范围每次请求从数据库加载，保证授权变更立即生效。令牌不落库，退出登录由客户端丢弃，
 * 服务端记录审计并依赖较短的有效期（默认 8 小时）。
 */
public class JwtService {

    /** JWT 解析结果。 */
    public record JwtClaims(String userId, String username, String roleCode) {
    }

    /** 签发结果。 */
    public record IssuedToken(String token, long expiresAt) {
    }

    private final SecretKey key;
    private final long ttlMs;
    private final Clock clock;

    public JwtService(String secretBase64, long ttlMs) {
        this(secretBase64, ttlMs, Clock.systemUTC());
    }

    public JwtService(String secretBase64, long ttlMs, Clock clock) {
        if (secretBase64 == null || secretBase64.isBlank()) {
            throw new IllegalArgumentException("JWT 签名密钥不能为空");
        }
        final byte[] raw;
        try {
            raw = Base64.getDecoder().decode(secretBase64.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("JWT 签名密钥不是合法的 Base64");
        }
        if (raw.length < 32) {
            throw new IllegalArgumentException("JWT 签名密钥长度至少为 32 字节");
        }
        if (ttlMs <= 0) {
            throw new IllegalArgumentException("JWT 有效期必须大于 0");
        }
        this.key = Keys.hmacShaKeyFor(raw);
        this.ttlMs = ttlMs;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public long ttlMs() {
        return ttlMs;
    }

    /** 为用户签发会话令牌。 */
    public IssuedToken issue(AuthPrincipal principal, long now) {
        Objects.requireNonNull(principal, "principal");
        if (principal.userId() == null) {
            throw new IllegalArgumentException("只有登录用户才能签发会话令牌");
        }
        long expiresAt = now + ttlMs;
        String token = Jwts.builder()
                .subject(principal.userId())
                .claim("username", principal.username())
                .claim("role", principal.roleCode())
                .issuedAt(new Date(now))
                .expiration(new Date(expiresAt))
                .signWith(key, Jwts.SIG.HS256)
                .compact();
        return new IssuedToken(token, expiresAt);
    }

    /** 校验并解析令牌；签名无效、格式错误或已过期时返回空。 */
    public Optional<JwtClaims> parse(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        try {
            Jws<Claims> jws = Jwts.parser()
                    .verifyWith(key)
                    .clock(() -> Date.from(clock.instant()))
                    .build()
                    .parseSignedClaims(token.trim());
            Claims claims = jws.getPayload();
            String userId = claims.getSubject();
            if (userId == null || userId.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(new JwtClaims(userId, claims.get("username", String.class), claims.get("role", String.class)));
        } catch (JwtException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
