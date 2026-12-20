package com.netops.platform.core.collector;

/**
 * 设备台账中与调度 / 入库相关的字段快照。
 */
public record DeviceRow(String id, String siteId, String name, String mgmtIp, String model, String profileCode,
                        String profileVersion, String credentialRef, boolean critical, String haGroupId,
                        String haRole, Long lastSeenAt, String lastStatus, boolean enabled, Long deletedAt) {
}
