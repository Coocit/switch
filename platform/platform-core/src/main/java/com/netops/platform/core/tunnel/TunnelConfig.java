package com.netops.platform.core.tunnel;

import java.util.Objects;

/**
 * 隧道站点配置快照（site + site_tunnel 联合读取）。
 *
 * <p>{@link #signature()} 覆盖全部影响建链的字段：配置变化后隧道管理器会断开旧连接并按新配置重建。
 */
public record TunnelConfig(String siteId, String siteCode, String tunnelId, String direction, String sshHost, int sshPort,
                           String sshUser, String keyRef, String hostKeyFingerprint, String localBind, String remoteForward,
                           int keepaliveIntervalSec, int keepaliveCountMax, boolean enabled, String siteTokenRef) {

    public static final String DIRECTION_CENTER_DIALS = "center_dials";

    public TunnelConfig {
        Objects.requireNonNull(siteId, "siteId");
        Objects.requireNonNull(sshHost, "sshHost");
        Objects.requireNonNull(sshUser, "sshUser");
        localBind = localBind == null || localBind.isBlank() ? "127.0.0.1:18443" : localBind.trim();
        remoteForward = remoteForward == null || remoteForward.isBlank() ? "127.0.0.1:8443" : remoteForward.trim();
        keepaliveIntervalSec = keepaliveIntervalSec <= 0 ? 30 : keepaliveIntervalSec;
        keepaliveCountMax = keepaliveCountMax <= 0 ? 3 : keepaliveCountMax;
    }

    /** 建链相关字段的签名（不含密钥内容；密钥内容变化由引用更新时间体现）。 */
    public String signature() {
        return String.join("|", direction, sshHost, String.valueOf(sshPort), sshUser, String.valueOf(keyRef),
                String.valueOf(hostKeyFingerprint), localBind, remoteForward, String.valueOf(keepaliveIntervalSec),
                String.valueOf(keepaliveCountMax), String.valueOf(enabled), String.valueOf(siteTokenRef));
    }

    /** 解析 host:port 形式的地址；端口越界或格式错误时抛出 IllegalArgumentException。 */
    public static HostPort parseHostPort(String value, String field) {
        String v = value == null ? "" : value.trim();
        int idx = v.lastIndexOf(':');
        if (idx <= 0 || idx == v.length() - 1) {
            throw new IllegalArgumentException(field + " 格式应为 主机:端口，当前为 " + v);
        }
        String host = v.substring(0, idx);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        int port;
        try {
            port = Integer.parseInt(v.substring(idx + 1));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(field + " 端口不是数字：" + v);
        }
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException(field + " 端口超出范围：" + v);
        }
        return new HostPort(host, port);
    }

    /** 主机与端口。 */
    public record HostPort(String host, int port) {
    }
}
