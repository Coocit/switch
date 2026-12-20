package com.netops.platform.core.tunnel;

/**
 * 隧道状态（站点状态页与 site.tunnel 事件使用）。
 */
public enum TunnelState {
    /** 隧道配置被停用。 */
    DISABLED("已停用"),
    /** 配置不完整或不受支持（缺私钥 / 站点令牌 / 主机指纹 / TLS 信任，或方向不受支持），不会尝试建链。 */
    CONFIG_ERROR("配置错误"),
    /** 正在建立 SSH 连接与端口转发。 */
    CONNECTING("连接中"),
    /** 端口转发已建立且最近一次同步成功。 */
    HEALTHY("正常"),
    /** 端口转发仍在，但同步连续失败（未达到断开阈值）。 */
    DEGRADED("同步异常"),
    /** SSH 建链失败或已断开，等待退避后重连。 */
    DOWN("已断开");

    private final String label;

    TunnelState(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }
}
