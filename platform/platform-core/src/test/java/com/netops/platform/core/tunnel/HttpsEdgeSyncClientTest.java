package com.netops.platform.core.tunnel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 以进程内 HTTPS 服务器模拟采集器回环服务，验证 TLS 信任、站点令牌头与应答解析。
 * 证书由 JDK 自带 keytool 生成（自签证书即作为 CA）。
 */
class HttpsEdgeSyncClientTest {

    private static final String PASS = "changeit";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    static Path dir;
    private static Path edgeStore;
    private static Path edgeCa;
    private static Path otherCa;

    private HttpsServer server;
    private final AtomicReference<String> seenToken = new AtomicReference<>();
    private final AtomicReference<JsonNode> seenBody = new AtomicReference<>();

    static void keytool(String... args) throws Exception {
        String exe = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        List<String> cmd = new java.util.ArrayList<>();
        cmd.add(exe);
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (p.waitFor() != 0) {
            throw new IllegalStateException("keytool 失败：" + out);
        }
    }

    static Path genStore(String name, String dname) throws Exception {
        Path store = dir.resolve(name + ".p12");
        keytool("-genkeypair", "-alias", "edge", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", dname,
                "-validity", "2", "-keystore", store.toString(), "-storetype", "PKCS12", "-storepass", PASS, "-keypass", PASS);
        return store;
    }

    static Path exportPem(Path store, String name) throws Exception {
        Path pem = dir.resolve(name + ".pem");
        keytool("-exportcert", "-rfc", "-alias", "edge", "-keystore", store.toString(), "-storetype", "PKCS12",
                "-storepass", PASS, "-file", pem.toString());
        return pem;
    }

    @BeforeAll
    static void certs() throws Exception {
        // CN 故意不是 127.0.0.1 且不带 SAN：验证只校验证书链、不校验主机名
        edgeStore = genStore("edge", "CN=netops-edge-loopback");
        edgeCa = exportPem(edgeStore, "edge-ca");
        otherCa = exportPem(genStore("other", "CN=other"), "other-ca");
    }

    private InetSocketAddress start(int status, String body) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(edgeStore)) {
            ks.load(in, PASS.toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, PASS.toCharArray());
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(ctx));
        server.createContext("/internal/v1/sync", ex -> {
            seenToken.set(ex.getRequestHeaders().getFirst("X-Site-Token"));
            seenBody.set(MAPPER.readTree(ex.getRequestBody()));
            byte[] out = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        return new InetSocketAddress("127.0.0.1", server.getAddress().getPort());
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    private static final String OK_BODY = "{\"code\":\"OK\",\"message\":\"success\",\"traceId\":\"t-1\",\"data\":{"
            + "\"ok\":true,\"serverTime\":1800000000123,\"collectorId\":\"edge-1\",\"siteId\":\"s-1\",\"version\":\"0.1.0\","
            + "\"slot\":\"STANDARD\",\"queue\":{\"count\":2,\"bytes\":900},\"lastCollectedAt\":1800000000000,"
            + "\"unknownField\":1,\"hasMore\":true,\"results\":[{\"protocol\":\"result/v0\",\"jobId\":\"j-d-1\",\"siteId\":\"s-1\","
            + "\"deviceId\":\"d-1\",\"collectedAt\":1800000000000,\"truncated\":false,\"error\":null,"
            + "\"values\":[{\"oid\":\"1.3.6.1.2.1.1.3.0\",\"type\":\"timeticks\",\"value\":42}]}]}}";

    @Test
    void syncParsesResponseAndSendsSiteToken() throws Exception {
        InetSocketAddress addr = start(200, OK_BODY);
        HttpsEdgeSyncClient client = new HttpsEdgeSyncClient(MAPPER, edgeCa, false, Duration.ofSeconds(5));
        assertNull(client.notReadyReason());
        EdgeSyncResponse resp = client.sync(addr, "tok-123", Map.of("serverTime", 1L, "jobs", List.of()), Duration.ofSeconds(5));
        assertEquals("tok-123", seenToken.get());
        assertEquals(1L, seenBody.get().get("serverTime").asLong());
        assertTrue(seenBody.get().get("jobs").isArray());
        assertEquals(1_800_000_000_123L, resp.serverTime());
        assertEquals("edge-1", resp.collectorId());
        assertEquals(2, resp.queue().count());
        assertEquals(900L, resp.queue().bytes());
        assertTrue(resp.more());
        assertEquals(1, resp.results().size());
        assertEquals("d-1", resp.results().get(0).deviceId());
        assertEquals("timeticks", resp.results().get(0).values().get(0).type());
    }

    @Test
    void rejectsCertificateFromUntrustedCa() throws Exception {
        InetSocketAddress addr = start(200, OK_BODY);
        HttpsEdgeSyncClient client = new HttpsEdgeSyncClient(MAPPER, otherCa, false, Duration.ofSeconds(5));
        TunnelException e = assertThrows(TunnelException.class, () -> client.sync(addr, "t", Map.of(), Duration.ofSeconds(5)));
        assertTrue(e.getMessage().startsWith("经隧道访问采集器失败"), e.getMessage());
        assertNull(seenToken.get(), "TLS 校验失败时不得发出站点令牌");
    }

    @Test
    void insecureModeSkipsVerification() throws Exception {
        InetSocketAddress addr = start(200, OK_BODY);
        HttpsEdgeSyncClient client = new HttpsEdgeSyncClient(MAPPER, null, true, Duration.ofSeconds(5));
        assertNotNull(client.sync(addr, "t", Map.of(), Duration.ofSeconds(5)));
    }

    @Test
    void mapsErrorResponses() throws Exception {
        InetSocketAddress addr = start(401, "{\"code\":\"NOP-2001\",\"message\":\"站点令牌无效\",\"traceId\":\"x\"}");
        HttpsEdgeSyncClient client = new HttpsEdgeSyncClient(MAPPER, edgeCa, false, Duration.ofSeconds(5));
        TunnelException e = assertThrows(TunnelException.class, () -> client.sync(addr, "bad", Map.of(), Duration.ofSeconds(5)));
        assertTrue(e.getMessage().contains("拒绝站点令牌"), e.getMessage());
        assertTrue(!e.getMessage().contains("bad"), "错误信息不得回显令牌");
        stop();
        InetSocketAddress addr2 = start(200, "not json");
        e = assertThrows(TunnelException.class, () -> client.sync(addr2, "t", Map.of(), Duration.ofSeconds(5)));
        assertTrue(e.getMessage().contains("不是合法 JSON"), e.getMessage());
        stop();
        InetSocketAddress addr3 = start(500, "{\"code\":\"NOP-5000\",\"message\":\"内部错误\"}");
        e = assertThrows(TunnelException.class, () -> client.sync(addr3, "t", Map.of(), Duration.ofSeconds(5)));
        assertTrue(e.getMessage().contains("HTTP 500") && e.getMessage().contains("内部错误"), e.getMessage());
    }

    @Test
    void notReadyWithoutTrustConfiguration() throws Exception {
        HttpsEdgeSyncClient none = new HttpsEdgeSyncClient(MAPPER, null, false, Duration.ofSeconds(1));
        assertTrue(none.notReadyReason().contains("netops.tunnel.ca-file"));
        TunnelException e = assertThrows(TunnelException.class,
                () -> none.sync(new InetSocketAddress("127.0.0.1", 1), "t", Map.of(), Duration.ofSeconds(1)));
        assertEquals(none.notReadyReason(), e.getMessage());

        Path empty = Files.writeString(dir.resolve("empty.pem"), "");
        assertTrue(new HttpsEdgeSyncClient(MAPPER, empty, false, Duration.ofSeconds(1)).notReadyReason().contains("TLS 信任配置无效"));
        assertTrue(new HttpsEdgeSyncClient(MAPPER, dir.resolve("missing.pem"), false, Duration.ofSeconds(1))
                .notReadyReason().contains("TLS 信任配置无效"));
    }

    @Test
    void connectionRefusedIsReported() throws Exception {
        int port;
        try (java.net.ServerSocket s = new java.net.ServerSocket(0)) {
            port = s.getLocalPort();
        }
        HttpsEdgeSyncClient client = new HttpsEdgeSyncClient(MAPPER, edgeCa, false, Duration.ofSeconds(2));
        TunnelException e = assertThrows(TunnelException.class,
                () -> client.sync(new InetSocketAddress("127.0.0.1", port), "t", Map.of(), Duration.ofSeconds(2)));
        assertTrue(e.getMessage().startsWith("经隧道访问采集器失败"), e.getMessage());
    }
}
