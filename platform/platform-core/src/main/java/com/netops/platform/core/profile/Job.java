package com.netops.platform.core.profile;

import java.util.List;
import java.util.Objects;

/**
 * 采集作业描述（内部协议 job/v0，见 06 接口设计 4.2 节）。
 * 字段顺序即 JSON 序列化顺序；边缘只执行通用 get / walk / table，不含厂商逻辑。
 */
public record Job(String protocol, String jobId, String siteId, String deviceId, String target,
                  String credentialRef, List<JobOp> ops, int intervalSec, int timeoutMs, int retries,
                  String slot) {

    public static final String PROTOCOL = "job/v0";

    public Job {
        protocol = protocol == null || protocol.isBlank() ? PROTOCOL : protocol;
        Objects.requireNonNull(jobId, "jobId");
        Objects.requireNonNull(siteId, "siteId");
        Objects.requireNonNull(deviceId, "deviceId");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(slot, "slot");
        if (ops == null || ops.isEmpty()) {
            throw new IllegalArgumentException("作业至少包含一个操作");
        }
        ops = List.copyOf(ops);
        if (intervalSec <= 0) {
            throw new IllegalArgumentException("采集周期必须大于 0");
        }
        if (timeoutMs <= 0) {
            throw new IllegalArgumentException("超时时间必须大于 0");
        }
        if (retries < 0) {
            throw new IllegalArgumentException("重试次数不能为负");
        }
    }
}
