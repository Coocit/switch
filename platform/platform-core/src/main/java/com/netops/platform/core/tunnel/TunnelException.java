package com.netops.platform.core.tunnel;

/**
 * 隧道建链或同步失败。消息可直接展示给运维人员，不得包含私钥、令牌等凭据内容。
 */
public class TunnelException extends Exception {

    public TunnelException(String message) {
        super(message);
    }

    public TunnelException(String message, Throwable cause) {
        super(message, cause);
    }
}
