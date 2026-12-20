package com.netops.platform.core.audit;

/**
 * 审计日志条目（只追加，不修改、不删除）。
 *
 * @param id         自增序号
 * @param siteId     所属站点；全局操作为 null
 * @param userId     操作人用户 ID；系统 / 令牌操作为 null
 * @param action     动作（如 device.create、alarm.ack）
 * @param objectType 对象类型（如 device、site）
 * @param objectId   对象 ID
 * @param before     变更前快照（JSON 文本）
 * @param after      变更后快照（JSON 文本）
 * @param ip         来源 IP
 * @param traceId    链路追踪 ID
 * @param at         发生时间（UTC 毫秒）
 */
public record AuditEntry(long id, String siteId, String userId, String action, String objectType,
                         String objectId, String before, String after, String ip, String traceId, long at) {
}
