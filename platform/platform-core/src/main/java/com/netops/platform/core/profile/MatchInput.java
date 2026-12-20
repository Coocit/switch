package com.netops.platform.core.profile;

/**
 * Profile 匹配输入：来自设备台账或一次系统信息采集。
 *
 * @param sysObjectId 设备 sysObjectID（如 1.3.6.1.4.1.12356.101.1.1101）
 * @param sysDescr    设备 sysDescr 文本
 * @param model       设备型号（如 FortiGate-110F）
 * @param fwVersion   固件版本（如 v7.6.1）
 */
public record MatchInput(String sysObjectId, String sysDescr, String model, String fwVersion) {

    public static MatchInput ofModel(String model, String fwVersion) {
        return new MatchInput(null, null, model, fwVersion);
    }
}
