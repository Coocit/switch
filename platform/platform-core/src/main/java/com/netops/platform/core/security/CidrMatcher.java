package com.netops.platform.core.security;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.regex.Pattern;

/**
 * CIDR 匹配（登录 IP 名单使用）。只解析字面量 IP，不对主机名做 DNS 解析。
 * 支持 IPv4（如 {@code 10.20.0.0/16}、{@code 10.20.1.5}）与 IPv6（如 {@code 2001:db8::/32}）。
 */
public final class CidrMatcher {

    private static final Pattern IPV4 = Pattern.compile("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$");
    private static final Pattern IPV6_CHARS = Pattern.compile("^[0-9a-fA-F:.]+$");

    private CidrMatcher() {
    }

    /** 判断 IP 是否落在 CIDR 网段内；任一侧格式非法或地址族不一致时返回 false。 */
    public static boolean matches(String cidr, String ip) {
        if (cidr == null || ip == null) {
            return false;
        }
        String rule = cidr.trim();
        String address = stripZone(ip.trim());
        if (rule.isEmpty() || address.isEmpty()) {
            return false;
        }
        int prefix;
        String networkPart = rule;
        int slash = rule.indexOf('/');
        if (slash >= 0) {
            networkPart = rule.substring(0, slash);
            try {
                prefix = Integer.parseInt(rule.substring(slash + 1));
            } catch (NumberFormatException e) {
                return false;
            }
        } else {
            prefix = -1;
        }
        byte[] network = literalBytes(networkPart);
        byte[] target = literalBytes(address);
        if (network == null || target == null || network.length != target.length) {
            return false;
        }
        int maxBits = network.length * 8;
        if (prefix == -1) {
            prefix = maxBits;
        }
        if (prefix < 0 || prefix > maxBits) {
            return false;
        }
        int fullBytes = prefix / 8;
        for (int i = 0; i < fullBytes; i++) {
            if (network[i] != target[i]) {
                return false;
            }
        }
        int remainBits = prefix % 8;
        if (remainBits > 0) {
            int mask = (0xFF << (8 - remainBits)) & 0xFF;
            if ((network[fullBytes] & mask) != (target[fullBytes] & mask)) {
                return false;
            }
        }
        return true;
    }

    private static String stripZone(String ip) {
        int pct = ip.indexOf('%');
        return pct >= 0 ? ip.substring(0, pct) : ip;
    }

    /** 解析字面量 IP 为字节数组；非字面量（主机名、非法文本）返回 null，不触发 DNS。 */
    private static byte[] literalBytes(String text) {
        boolean v4 = IPV4.matcher(text).matches();
        boolean v6 = !v4 && text.indexOf(':') >= 0 && IPV6_CHARS.matcher(text).matches();
        if (!v4 && !v6) {
            return null;
        }
        try {
            // 字面量 IP 由 InetAddress 直接解析，不查询 DNS
            return InetAddress.getByName(text).getAddress();
        } catch (UnknownHostException e) {
            return null;
        }
    }
}
