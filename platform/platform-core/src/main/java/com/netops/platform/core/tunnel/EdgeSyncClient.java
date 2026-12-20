package com.netops.platform.core.tunnel;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Map;

/**
 * 经隧道访问采集器回环服务（{@code POST https://<localBind>/internal/v1/sync}，头 {@code X-Site-Token}）。
 */
public interface EdgeSyncClient {

    /** 是否已具备发起请求的条件（例如已配置 TLS 信任）；未就绪时返回原因，就绪返回 null。 */
    String notReadyReason();

    EdgeSyncResponse sync(InetSocketAddress address, String siteToken, Map<String, Object> request, Duration timeout)
            throws TunnelException;
}
