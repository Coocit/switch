package com.netops.platform.api.common;

import java.util.regex.Pattern;

/** 字面量 IP 地址校验（IPv4 / IPv6），不做 DNS 解析。 */
public final class IpLiteral {

    private static final Pattern IPV4 = Pattern.compile("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$");
    private static final Pattern IPV6_CHARS = Pattern.compile("^[0-9a-fA-F:.]+$");

    private IpLiteral() {
    }

    public static boolean isValid(String text) {
        if (text == null) {
            return false;
        }
        String s = text.trim();
        if (IPV4.matcher(s).matches()) {
            for (String part : s.split("\\.")) {
                int v;
                try {
                    v = Integer.parseInt(part);
                } catch (NumberFormatException e) {
                    return false;
                }
                if (v > 255) {
                    return false;
                }
            }
            return true;
        }
        // IPv6：至少包含一个冒号与十六进制字符或 :: 压缩写法
        if (s.indexOf(':') < 0 || !IPV6_CHARS.matcher(s).matches() || s.indexOf(':') != s.lastIndexOf(':') && s.contains(":::")) {
            return false;
        }
        if (!s.contains("::")) {
            // 非压缩写法最多 8 组
            String[] groups = s.split(":", -1);
            if (groups.length != 8) {
                return false;
            }
            for (String g : groups) {
                if (g.isEmpty() || g.length() > 4) {
                    return false;
                }
            }
        } else {
            if (s.indexOf("::") != s.lastIndexOf("::")) {
                return false;
            }
            for (String g : s.split(":", -1)) {
                if (g.length() > 4) {
                    return false;
                }
            }
        }
        return true;
    }
}
