package com.netops.platform.core.collector;

import java.util.List;

/**
 * 采集结果（内部协议 result/v0，见 06 接口设计 4.3 节）。
 *
 * @param protocol    协议标识，固定 "result/v0"
 * @param jobId       作业 ID
 * @param siteId      站点 ID（信息性，以采集器长期令牌绑定的站点为准）
 * @param deviceId    设备 ID
 * @param collectedAt 采集时刻（UTC 毫秒，由边缘在采集完成时记录）
 * @param values      返回值列表
 * @param truncated   是否因 maxRows 截断
 * @param error       采集失败信息；成功时为 null
 */
public record ResultPayload(String protocol, String jobId, String siteId, String deviceId, Long collectedAt,
                            List<ResultValue> values, Boolean truncated, ResultError error) {

    public static final String PROTOCOL = "result/v0";

    public ResultPayload {
        values = values == null ? List.of() : List.copyOf(values);
    }

    /**
     * 单个返回值。
     *
     * @param oid   数值化 OID（表列返回带索引后缀，如 1.3.6.1.2.1.2.2.1.8.1）
     * @param index 表索引（可选，如接口 ifIndex）
     * @param type  SNMP 类型（integer / gauge / counter / counter64 / string / oid / timeticks）
     * @param value 取值（数值或字符串）
     */
    public record ResultValue(String oid, String index, String type, Object value) {
    }

    /** 采集失败信息。 */
    public record ResultError(String code, String message) {
    }
}
