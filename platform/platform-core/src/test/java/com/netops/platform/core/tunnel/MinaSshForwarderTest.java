package com.netops.platform.core.tunnel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.forward.AcceptAllForwardingFilter;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 以进程内 MINA SSH 服务器验证真实的 SSH 建链、主机指纹校验、公钥认证与本地端口转发。
 */
class MinaSshForwarderTest {

    @TempDir
    Path dir;
    private SshServer sshd;
    private ServerSocket echo;
    private Thread echoThread;
    private KeyPair clientKey;
    private String hostFingerprint;
    private final MinaSshForwarder forwarder = new MinaSshForwarder();

    static KeyPair rsaKey() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        return g.generateKeyPair();
    }

    static String pkcs8Pem(KeyPair kp) {
        return "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(kp.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n";
    }

    @BeforeEach
    void setUp() throws Exception {
        clientKey = rsaKey();
        PublicKey allowed = clientKey.getPublic();
        sshd = SshServer.setUpDefaultServer();
        sshd.setHost("127.0.0.1");
        sshd.setPort(0);
        SimpleGeneratorHostKeyProvider hostKeys = new SimpleGeneratorHostKeyProvider(dir.resolve("host.ser"));
        hostKeys.setAlgorithm("EC");
        sshd.setKeyPairProvider(hostKeys);
        sshd.setPublickeyAuthenticator((user, key, session) -> "tunnel".equals(user) && key.equals(allowed));
        sshd.setForwardingFilter(AcceptAllForwardingFilter.INSTANCE);
        sshd.start();
        KeyPair hostKey = hostKeys.loadKeys(null).iterator().next();
        hostFingerprint = MinaSshForwarder.fingerprint(hostKey.getPublic());

        echo = new ServerSocket(0, 10, java.net.InetAddress.getLoopbackAddress());
        echoThread = new Thread(() -> {
            while (!echo.isClosed()) {
                try (Socket s = echo.accept()) {
                    InputStream in = s.getInputStream();
                    OutputStream out = s.getOutputStream();
                    byte[] buf = new byte[256];
                    int n = in.read(buf);
                    if (n > 0) {
                        out.write(("echo:" + new String(buf, 0, n, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                } catch (Exception ignored) {
                    // 关闭时退出
                }
            }
        });
        echoThread.setDaemon(true);
        echoThread.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        echo.close();
        if (sshd.isStarted()) {
            sshd.stop(true);
        }
    }

    private TunnelConfig config(String fingerprint, String user) {
        return new TunnelConfig("s-1", "SH-BROKER-01", "tn-1", "center_dials", "127.0.0.1", sshd.getPort(), user, "secret://k",
                fingerprint, "127.0.0.1:0", "127.0.0.1:" + echo.getLocalPort(), 5, 3, true, "secret://t");
    }

    private static String roundTrip(InetSocketAddress addr, String text) throws Exception {
        try (Socket s = new Socket(addr.getHostString(), addr.getPort())) {
            s.setSoTimeout(5_000);
            s.getOutputStream().write(text.getBytes(StandardCharsets.UTF_8));
            s.getOutputStream().flush();
            byte[] buf = new byte[256];
            int n = s.getInputStream().read(buf);
            return new String(buf, 0, Math.max(n, 0), StandardCharsets.UTF_8);
        }
    }

    @Test
    void forwardsTrafficThroughSsh() throws Exception {
        assertTrue(hostFingerprint.startsWith("SHA256:"), hostFingerprint);
        try (SshForwarder.Forward f = forwarder.open(config(hostFingerprint, "tunnel"), pkcs8Pem(clientKey), Duration.ofSeconds(10))) {
            assertTrue(f.isOpen());
            assertTrue(f.localAddress().getPort() > 0, "localBind 端口 0 应由系统分配");
            assertEquals("echo:ping", roundTrip(f.localAddress(), "ping"));
            // 指纹比较容忍大小写前缀与尾部 '='
            String variant = "sha256:" + hostFingerprint.substring(7) + "=";
            try (SshForwarder.Forward f2 = forwarder.open(config(variant, "tunnel"), pkcs8Pem(clientKey), Duration.ofSeconds(10))) {
                assertEquals("echo:again", roundTrip(f2.localAddress(), "again"));
            }
        }
    }

    @Test
    void detectsServerShutdown() throws Exception {
        SshForwarder.Forward f = forwarder.open(config(hostFingerprint, "tunnel"), pkcs8Pem(clientKey), Duration.ofSeconds(10));
        sshd.stop(true);
        long deadline = System.currentTimeMillis() + 5_000;
        while (f.isOpen() && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertFalse(f.isOpen(), "服务器关闭后转发应不可用");
        f.close();
    }

    @Test
    void rejectsWrongHostFingerprint() {
        TunnelException e = assertThrows(TunnelException.class, () -> forwarder.open(
                config("SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", "tunnel"), pkcs8Pem(clientKey), Duration.ofSeconds(10)));
        assertTrue(e.getMessage().contains("主机指纹不匹配"), e.getMessage());
        assertTrue(e.getMessage().contains(hostFingerprint), "应给出实际指纹便于核对：" + e.getMessage());
    }

    @Test
    void rejectsMissingFingerprintWithoutConnecting() {
        TunnelException e = assertThrows(TunnelException.class,
                () -> forwarder.open(config(" ", "tunnel"), pkcs8Pem(clientKey), Duration.ofSeconds(10)));
        assertTrue(e.getMessage().contains("未配置主机指纹"));
    }

    @Test
    void rejectsUnauthorizedKeyAndUser() throws Exception {
        TunnelException e = assertThrows(TunnelException.class,
                () -> forwarder.open(config(hostFingerprint, "tunnel"), pkcs8Pem(rsaKey()), Duration.ofSeconds(10)));
        assertTrue(e.getMessage().contains("SSH 认证失败"), e.getMessage());
        e = assertThrows(TunnelException.class,
                () -> forwarder.open(config(hostFingerprint, "root"), pkcs8Pem(clientKey), Duration.ofSeconds(10)));
        assertTrue(e.getMessage().contains("SSH 认证失败"), e.getMessage());
    }

    @Test
    void reportsConnectFailureAndBadKey() throws Exception {
        int closedPort;
        try (ServerSocket s = new ServerSocket(0)) {
            closedPort = s.getLocalPort();
        }
        TunnelConfig cfg = new TunnelConfig("s-1", "C", "t", "center_dials", "127.0.0.1", closedPort, "tunnel", "k",
                hostFingerprint, "127.0.0.1:0", "127.0.0.1:1", 5, 3, true, "t");
        TunnelException e = assertThrows(TunnelException.class, () -> forwarder.open(cfg, pkcs8Pem(clientKey), Duration.ofSeconds(5)));
        assertTrue(e.getMessage().startsWith("无法连接 127.0.0.1:" + closedPort), e.getMessage());

        e = assertThrows(TunnelException.class, () -> forwarder.open(config(hostFingerprint, "tunnel"), "not a key", Duration.ofSeconds(5)));
        assertTrue(e.getMessage().contains("无法解析 SSH 私钥"));
        assertFalse(e.getMessage().contains("not a key"), "错误信息不得回显私钥内容");
        e = assertThrows(TunnelException.class, () -> forwarder.open(config(hostFingerprint, "tunnel"), " ", Duration.ofSeconds(5)));
        assertTrue(e.getMessage().contains("私钥为空"));
    }

    @Test
    void reportsLocalBindConflict() throws Exception {
        try (ServerSocket busy = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            TunnelConfig cfg = new TunnelConfig("s-1", "C", "t", "center_dials", "127.0.0.1", sshd.getPort(), "tunnel", "k",
                    hostFingerprint, "127.0.0.1:" + busy.getLocalPort(), "127.0.0.1:" + echo.getLocalPort(), 5, 3, true, "t");
            TunnelException e = assertThrows(TunnelException.class, () -> forwarder.open(cfg, pkcs8Pem(clientKey), Duration.ofSeconds(10)));
            assertTrue(e.getMessage().contains("本地端口转发建立失败"), e.getMessage());
        }
    }

    @Test
    void normalizeFingerprint() {
        AtomicReference<String> r = new AtomicReference<>(MinaSshForwarder.normalizeFingerprint(" SHA256:abc== "));
        assertEquals("abc", r.get());
        assertEquals("abc", MinaSshForwarder.normalizeFingerprint("abc"));
        assertEquals("", MinaSshForwarder.normalizeFingerprint(null));
    }
}
