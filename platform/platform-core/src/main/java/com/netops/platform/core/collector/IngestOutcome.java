package com.netops.platform.core.collector;

/**
 * 单条结果入库结论：accepted（已入库）/ duplicate（幂等重复）/ rejected（被拒绝）。
 */
public record IngestOutcome(String jobId, String deviceId, String status, String message) {

    public static final String ACCEPTED = "accepted";
    public static final String DUPLICATE = "duplicate";
    public static final String REJECTED = "rejected";

    public static IngestOutcome accepted(String jobId, String deviceId, String message) {
        return new IngestOutcome(jobId, deviceId, ACCEPTED, message);
    }

    public static IngestOutcome duplicate(String jobId, String deviceId) {
        return new IngestOutcome(jobId, deviceId, DUPLICATE, "重复结果已忽略");
    }

    public static IngestOutcome rejected(String jobId, String deviceId, String message) {
        return new IngestOutcome(jobId, deviceId, REJECTED, message);
    }
}
