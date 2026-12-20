package com.netops.platform.core.alarm;

/**
 * 告警实例（对应 {@code alarm_event} 表）。
 *
 * @param id          告警 ID（a-xxxxxxxx）
 * @param siteId      站点 ID
 * @param deviceId    设备 ID（可为空：站点级告警）
 * @param haGroupId   HA 组 ID（HA 组去重时记录）
 * @param ruleId      规则 ID（离线等派生告警为空）
 * @param type        告警类型（如 device_offline、clock_skew）
 * @param level       级别（P1 最高 … P4 最低）
 * @param state       状态（见 {@link AlarmState}，以名称字符串存储）
 * @param title       标题
 * @param firstAt     首次触发时间（UTC 毫秒）
 * @param lastAt      最近触发时间（UTC 毫秒）
 * @param recoveredAt 恢复时间
 * @param ackedBy     确认人用户 ID
 * @param ackedAt     确认时间
 * @param ackedNote   确认备注
 * @param clearedAt   清除时间
 * @param suppressed  是否被抑制（如 HA 切换抑制窗口内）
 * @param count       触发次数（合并计数）
 * @param dedupKey    去重键
 */
public record AlarmEvent(String id, String siteId, String deviceId, String haGroupId, String ruleId,
                         String type, String level, String state, String title, long firstAt, long lastAt,
                         Long recoveredAt, String ackedBy, Long ackedAt, String ackedNote, Long clearedAt,
                         boolean suppressed, int count, String dedupKey) {
}
