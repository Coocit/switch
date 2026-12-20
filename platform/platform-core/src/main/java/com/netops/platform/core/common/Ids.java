package com.netops.platform.core.common;

import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * 业务 ID 生成器：前缀 + "-" + 8 位小写十六进制随机数（如 {@code s-3fa9c2d1}）。
 * 随机源使用 {@link SecureRandom}，避免可预测的连续 ID。
 */
public final class Ids {

    public static final String SITE = "s";
    public static final String DEVICE = "d";
    public static final String COLLECTOR = "c";
    public static final String JOB = "j";
    public static final String ALARM = "a";
    public static final String ALARM_RULE = "r";
    public static final String USER = "u";
    public static final String TOKEN = "t";
    public static final String HA_GROUP = "h";
    public static final String AREA = "ar";
    public static final String DEVICE_GROUP = "g";
    public static final String LINK = "l";
    public static final String NODE = "n";
    public static final String CHECKPOINT = "k";
    public static final String TASK = "tk";
    public static final String REPORT = "rp";
    public static final String TUNNEL = "tn";
    public static final String ENROLL = "et";
    public static final String SECRET = "sec";

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();

    private Ids() {
    }

    public static String newId(String prefix) {
        if (prefix == null || prefix.isBlank()) {
            throw new IllegalArgumentException("ID 前缀不能为空");
        }
        byte[] bytes = new byte[4];
        RANDOM.nextBytes(bytes);
        return prefix + "-" + HEX.formatHex(bytes);
    }
}
