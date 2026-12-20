package com.netops.platform.core.tunnel;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.netops.platform.core.collector.ResultPayload;
import java.util.List;

/**
 * 采集器隧道同步应答的 data 部分（与边缘端 protocol.TunnelSyncResponse 字段一致）。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record EdgeSyncResponse(Boolean ok, Long serverTime, String collectorId, String siteId, String version, String slot,
                               Queue queue, Long lastCollectedAt, Long clockSkewHint, List<ResultPayload> results,
                               Boolean hasMore) {

    public EdgeSyncResponse {
        results = results == null ? List.of() : List.copyOf(results);
    }

    /** 采集器本地队列积压。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Queue(Integer count, Long bytes) {
    }

    public boolean more() {
        return Boolean.TRUE.equals(hasMore);
    }
}
