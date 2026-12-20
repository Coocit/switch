package com.netops.platform.core.collector;

/**
 * 采集器 / Agent 信息（对应 {@code collector} 表，不含令牌摘要）。
 */
public record CollectorInfo(String id, String siteId, String name, String role, String status, String version,
                            String arch, Long lastHeartbeatAt, String capabilities, int queueCount, long queueBytes,
                            Long clockSkewMs, Long enrolledAt, Long revokedAt) {

    public static final String ROLE_COLLECTOR = "collector";
    public static final String ROLE_AGENT = "agent";
    public static final String STATUS_ONLINE = "online";
    public static final String STATUS_OFFLINE = "offline";
}
