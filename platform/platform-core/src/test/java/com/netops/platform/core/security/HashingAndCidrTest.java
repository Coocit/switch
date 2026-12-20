package com.netops.platform.core.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class HashingAndCidrTest {

    @Test
    void sha256MatchesKnownVectorAndTokenIsRandom() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", Hashing.sha256Hex("abc"));
        assertThrows(IllegalArgumentException.class, () -> Hashing.sha256Hex(null));

        String a = Hashing.randomToken("nop");
        String b = Hashing.randomToken("nop");
        assertTrue(a.startsWith("nop_"));
        assertEquals(4 + 43, a.length());
        assertNotEquals(a, b);
        assertTrue(Hashing.constantTimeEquals(a, a));
        assertFalse(Hashing.constantTimeEquals(a, b));
        assertFalse(Hashing.constantTimeEquals(a, null));
        assertFalse(Hashing.constantTimeEquals(null, null));
    }

    @Test
    void cidrMatchesIpv4Ranges() {
        assertTrue(CidrMatcher.matches("10.20.0.0/16", "10.20.5.9"));
        assertTrue(CidrMatcher.matches("10.20.0.0/16", "10.20.255.255"));
        assertFalse(CidrMatcher.matches("10.20.0.0/16", "10.21.0.1"));
        assertTrue(CidrMatcher.matches("192.168.1.7", "192.168.1.7"));
        assertFalse(CidrMatcher.matches("192.168.1.7", "192.168.1.8"));
        assertTrue(CidrMatcher.matches("0.0.0.0/0", "8.8.8.8"));
        assertTrue(CidrMatcher.matches("10.1.2.3/32", "10.1.2.3"));
        assertFalse(CidrMatcher.matches("10.1.2.3/32", "10.1.2.4"));
        // 非整字节前缀
        assertTrue(CidrMatcher.matches("172.16.0.0/12", "172.31.255.1"));
        assertFalse(CidrMatcher.matches("172.16.0.0/12", "172.32.0.1"));
    }

    @Test
    void cidrMatchesIpv6AndRejectsInvalidInput() {
        assertTrue(CidrMatcher.matches("2001:db8::/32", "2001:db8::1"));
        assertFalse(CidrMatcher.matches("2001:db8::/32", "2001:db9::1"));
        assertTrue(CidrMatcher.matches("::1", "0:0:0:0:0:0:0:1"));
        // 地址族不一致
        assertFalse(CidrMatcher.matches("10.0.0.0/8", "2001:db8::1"));
        // 主机名、非法文本不做 DNS 解析，直接不匹配
        assertFalse(CidrMatcher.matches("example.com", "10.0.0.1"));
        assertFalse(CidrMatcher.matches("10.0.0.0/8", "example.com"));
        assertFalse(CidrMatcher.matches("10.0.0.0/33", "10.0.0.1"));
        assertFalse(CidrMatcher.matches("10.0.0.0/abc", "10.0.0.1"));
        assertFalse(CidrMatcher.matches(null, "10.0.0.1"));
        assertFalse(CidrMatcher.matches("10.0.0.0/8", null));
        assertFalse(CidrMatcher.matches(" ", "10.0.0.1"));
        // 带区域 ID 的 IPv6 链接本地地址
        assertTrue(CidrMatcher.matches("fe80::/10", "fe80::1%eth0"));
    }
}
