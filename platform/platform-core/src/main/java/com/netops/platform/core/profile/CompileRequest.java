package com.netops.platform.core.profile;

import com.netops.platform.core.common.Ids;
import com.netops.platform.core.schedule.SlotParams;
import com.netops.platform.core.schedule.TimeSlot;
import java.util.Objects;

/**
 * 作业编译请求。
 *
 * @param jobId          作业 ID；为空时自动生成（j-xxxxxxxx）
 * @param siteId         站点 ID
 * @param deviceId       设备 ID
 * @param target         采集目标地址（设备管理 IP）
 * @param credentialRef  凭据引用（如 cred://d-1001/snmp），不携带明文
 * @param profile        生效 Profile
 * @param slot           当前档位
 * @param criticalDevice 是否核心设备（交易时段 120 秒，否则 300 秒）
 * @param params         档位采集参数
 * @param timeoutMs      单作业超时（毫秒）；为空取默认 3000
 * @param retries        失败重试次数；为空取默认 1
 */
public record CompileRequest(String jobId, String siteId, String deviceId, String target,
                             String credentialRef, ResolvedProfile profile, TimeSlot slot,
                             boolean criticalDevice, SlotParams params, Integer timeoutMs, Integer retries) {

    public static final int DEFAULT_TIMEOUT_MS = 3000;
    public static final int DEFAULT_RETRIES = 1;

    public CompileRequest {
        jobId = jobId == null || jobId.isBlank() ? Ids.newId(Ids.JOB) : jobId;
        Objects.requireNonNull(siteId, "siteId");
        Objects.requireNonNull(deviceId, "deviceId");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(profile, "profile");
        Objects.requireNonNull(slot, "slot");
        params = params == null ? SlotParams.defaults() : params;
        timeoutMs = timeoutMs == null ? DEFAULT_TIMEOUT_MS : timeoutMs;
        retries = retries == null ? DEFAULT_RETRIES : retries;
        if (timeoutMs <= 0) {
            throw new IllegalArgumentException("timeoutMs 必须大于 0");
        }
        if (retries < 0) {
            throw new IllegalArgumentException("retries 不能为负");
        }
    }

    public static CompileRequest of(String siteId, String deviceId, String target, String credentialRef,
                                    ResolvedProfile profile, TimeSlot slot, boolean criticalDevice, SlotParams params) {
        return new CompileRequest(null, siteId, deviceId, target, credentialRef, profile, slot,
                criticalDevice, params, null, null);
    }
}
