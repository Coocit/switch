package com.netops.platform.core.tunnel;

/**
 * 隧道运行时状态快照（内存态，中心重启后重新建链并刷新）。
 *
 * @param clockSkewMs       采集器时钟相对中心的偏差（毫秒，正数表示采集器偏快），按往返中点估算
 * @param clockSkewWarning  偏差绝对值超过阈值（默认 2 秒）时为 true
 */
public record TunnelStatus(String siteId, TunnelState state, String stateLabel, String message, Long connectedAt,
                           Long lastSyncAt, Long lastSuccessAt, int consecutiveFailures, int reconnects, Long nextRetryAt,
                           Long clockSkewMs, boolean clockSkewWarning, Integer queueCount, Long queueBytes,
                           String collectorId, String collectorVersion, String localAddress, int lastAccepted,
                           int lastDuplicate, int lastRejected, long updatedAt) {
}
