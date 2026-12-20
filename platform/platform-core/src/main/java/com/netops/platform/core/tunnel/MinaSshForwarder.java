package com.netops.platform.core.tunnel;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.PublicKey;
import java.time.Duration;
import java.util.Collection;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.future.ConnectFuture;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.NamedResource;
import org.apache.sshd.common.config.keys.FilePasswordProvider;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.digest.BuiltinDigests;
import org.apache.sshd.common.util.net.SshdSocketAddress;
import org.apache.sshd.common.util.security.SecurityUtils;
import org.apache.sshd.core.CoreModuleProperties;
import org.apache.sshd.client.session.forward.ExplicitPortForwardingTracker;

/**
 * 基于 Apache MINA sshd 的 SSH 本地端口转发。
 *
 * <ul>
 *   <li>主机指纹必须预先配置（{@code SHA256:...}，可用 {@code ssh-keyscan -p <端口> <主机> | ssh-keygen -lf -} 获取），
 *       不匹配或未配置时拒绝连接（fail closed），不使用 known_hosts、不自动信任首次连接；</li>
 *   <li>仅公钥认证；私钥支持 RSA / ECDSA（PEM 或 OpenSSH 格式）。当前运行时未引入 EdDSA 提供者，Ed25519 私钥无法加载；</li>
 *   <li>每条隧道使用独立的 {@link SshClient}，心跳间隔与无应答上限取自站点隧道配置。</li>
 * </ul>
 */
public class MinaSshForwarder implements SshForwarder {

    @Override
    public Forward open(TunnelConfig config, String privateKeyPem, Duration timeout) throws TunnelException {
        String expected = normalizeFingerprint(config.hostKeyFingerprint());
        if (expected.isEmpty()) {
            throw new TunnelException("未配置主机指纹（hostKeyFingerprint），拒绝建立隧道");
        }
        TunnelConfig.HostPort local;
        TunnelConfig.HostPort remote;
        try {
            local = TunnelConfig.parseHostPort(config.localBind(), "localBind");
            remote = TunnelConfig.parseHostPort(config.remoteForward(), "remoteForward");
        } catch (IllegalArgumentException e) {
            throw new TunnelException(e.getMessage());
        }
        Collection<KeyPair> keys = loadKeys(privateKeyPem);

        AtomicReference<String> actualFingerprint = new AtomicReference<>();
        SshClient client = SshClient.setUpDefaultClient();
        client.setServerKeyVerifier((session, remoteAddress, serverKey) -> {
            String actual = fingerprint(serverKey);
            actualFingerprint.set(actual);
            return normalizeFingerprint(actual).equals(expected);
        });
        CoreModuleProperties.HEARTBEAT_INTERVAL.set(client, Duration.ofSeconds(config.keepaliveIntervalSec()));
        CoreModuleProperties.HEARTBEAT_NO_REPLY_MAX.set(client, config.keepaliveCountMax());
        client.start();
        ClientSession session = null;
        try {
            ConnectFuture future;
            try {
                future = client.connect(config.sshUser(), config.sshHost(), config.sshPort());
                future.verify(timeout);
            } catch (IOException e) {
                throw new TunnelException("无法连接 " + config.sshHost() + ":" + config.sshPort() + "：" + rootMessage(e), e);
            }
            session = future.getSession();
            for (KeyPair kp : keys) {
                session.addPublicKeyIdentity(kp);
            }
            try {
                session.auth().verify(timeout);
            } catch (IOException e) {
                String actual = actualFingerprint.get();
                if (actual != null && !normalizeFingerprint(actual).equals(expected)) {
                    throw new TunnelException("主机指纹不匹配：期望 SHA256:" + expected + "，实际 " + actual, e);
                }
                throw new TunnelException("SSH 认证失败（检查 sshUser 与私钥是否已授权）：" + rootMessage(e), e);
            }
            ExplicitPortForwardingTracker tracker;
            try {
                tracker = session.createLocalPortForwardingTracker(
                        new SshdSocketAddress(local.host(), local.port()), new SshdSocketAddress(remote.host(), remote.port()));
            } catch (IOException e) {
                throw new TunnelException("本地端口转发建立失败（" + config.localBind() + " 可能已被占用）：" + rootMessage(e), e);
            }
            SshdSocketAddress bound = tracker.getBoundAddress();
            return new MinaForward(client, session, tracker, new InetSocketAddress(bound.getHostName(), bound.getPort()));
        } catch (TunnelException | RuntimeException e) {
            closeQuietly(session);
            client.stop();
            throw e;
        }
    }

    /** 计算公钥的 SHA-256 指纹（{@code SHA256:<base64 无填充>}，与 ssh-keygen -lf 输出一致）。 */
    public static String fingerprint(PublicKey key) {
        return KeyUtils.getFingerPrint(BuiltinDigests.sha256, key);
    }

    /** 去掉前缀 SHA256: 与首尾空白、尾部 '='，便于与不同工具输出比较。 */
    static String normalizeFingerprint(String fp) {
        if (fp == null) {
            return "";
        }
        String v = fp.trim();
        if (v.regionMatches(true, 0, "SHA256:", 0, 7)) {
            v = v.substring(7);
        }
        while (v.endsWith("=")) {
            v = v.substring(0, v.length() - 1);
        }
        return v;
    }

    static Collection<KeyPair> loadKeys(String privateKeyPem) throws TunnelException {
        if (privateKeyPem == null || privateKeyPem.isBlank()) {
            throw new TunnelException("SSH 私钥为空");
        }
        try {
            Collection<KeyPair> keys = SecurityUtils.getKeyPairResourceParser()
                    .loadKeyPairs(null, NamedResource.ofName("tunnel-key"), FilePasswordProvider.EMPTY, privateKeyPem);
            if (keys == null || keys.isEmpty()) {
                throw new TunnelException("无法解析 SSH 私钥（支持 RSA / ECDSA 的 PEM 或 OpenSSH 格式，不支持带口令的私钥）");
            }
            return keys;
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            // 异常信息可能包含密钥片段的解析位置，不透传原始消息
            throw new TunnelException("无法解析 SSH 私钥（支持 RSA / ECDSA 的 PEM 或 OpenSSH 格式，不支持带口令的私钥）");
        }
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        String m = t.getMessage();
        return m == null || m.isBlank() ? t.getClass().getSimpleName() : m;
    }

    private static void closeQuietly(ClientSession session) {
        if (session != null) {
            try {
                session.close(true);
            } catch (RuntimeException ignored) {
                // 关闭失败不影响后续重连
            }
        }
    }

    private static final class MinaForward implements Forward {
        private final SshClient client;
        private final ClientSession session;
        private final ExplicitPortForwardingTracker tracker;
        private final InetSocketAddress local;

        MinaForward(SshClient client, ClientSession session, ExplicitPortForwardingTracker tracker, InetSocketAddress local) {
            this.client = client;
            this.session = session;
            this.tracker = tracker;
            this.local = local;
        }

        @Override
        public InetSocketAddress localAddress() {
            return local;
        }

        @Override
        public boolean isOpen() {
            return session.isOpen() && !session.isClosing() && tracker.isOpen();
        }

        @Override
        public void close() {
            try {
                tracker.close();
            } catch (IOException | RuntimeException ignored) {
                // 忽略
            }
            closeQuietly(session);
            client.stop();
        }
    }
}
