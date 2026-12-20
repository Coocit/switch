package com.netops.platform.core.tunnel;

import java.net.InetSocketAddress;
import java.time.Duration;

/**
 * SSH 本地端口转发（等价于 {@code ssh -N -L localBind:remoteForward user@host -p port}）。
 */
public interface SshForwarder extends AutoCloseable {

    /**
     * 建立 SSH 会话（校验主机指纹、公钥认证）并开启本地端口转发。
     *
     * @param privateKeyPem 私钥 PEM / OpenSSH 文本（调用方从 SecretStore 解密得到，不得记录日志）
     */
    Forward open(TunnelConfig config, String privateKeyPem, Duration timeout) throws TunnelException;

    @Override
    default void close() {
    }

    /** 一条已建立的端口转发。 */
    interface Forward extends AutoCloseable {

        /** 实际绑定的本地地址（localBind 端口为 0 时由系统分配）。 */
        InetSocketAddress localAddress();

        /** SSH 会话与转发是否仍然可用。 */
        boolean isOpen();

        @Override
        void close();
    }
}
