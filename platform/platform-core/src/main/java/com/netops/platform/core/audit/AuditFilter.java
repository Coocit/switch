package com.netops.platform.core.audit;

/**
 * 审计检索条件（全部可空；limit 默认 50、最大 500）。
 */
public record AuditFilter(String siteId, String userId, String action, String objectType, String objectId,
                          Long fromAt, Long toAt, Integer limit, Integer offset) {

    public static final int DEFAULT_LIMIT = 50;
    public static final int MAX_LIMIT = 500;

    public AuditFilter {
        limit = limit == null ? DEFAULT_LIMIT : Math.min(Math.max(limit, 1), MAX_LIMIT);
        offset = offset == null ? 0 : Math.max(offset, 0);
        if (fromAt != null && toAt != null && fromAt > toAt) {
            throw new IllegalArgumentException("审计检索时间范围无效：fromAt 不能晚于 toAt");
        }
    }

    public static AuditFilter bySite(String siteId) {
        return new AuditFilter(siteId, null, null, null, null, null, null, null, null);
    }
}
