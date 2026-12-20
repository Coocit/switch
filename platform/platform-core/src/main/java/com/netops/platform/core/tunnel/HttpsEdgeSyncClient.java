package com.netops.platform.core.tunnel;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * 经隧道以 HTTPS 调用采集器回环服务。
 *
 * <p>TLS 信任：使用 {@code caFile}（PEM，可含多张证书）校验采集器证书链。连接目标恒为 SSH 本地转发端口
 * （127.0.0.1），对端身份已由 SSH 主机指纹认证，因此不做证书主机名校验；证书链仍必须由受信任 CA 签发。
 * 仅当显式开启 {@code insecureSkipVerify}（开发联调）时跳过证书校验。
 */
public class HttpsEdgeSyncClient implements EdgeSyncClient {

    public static final String HEADER_SITE_TOKEN = "X-Site-Token";
    private static final String SYNC_PATH = "/internal/v1/sync";

    private final ObjectMapper mapper;
    private final HttpClient http;
    private final String notReadyReason;

    public HttpsEdgeSyncClient(ObjectMapper mapper, Path caFile, boolean insecureSkipVerify, Duration connectTimeout) {
        this.mapper = mapper.copy().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        SSLContext ctx = null;
        String reason = null;
        try {
            if (caFile != null) {
                ctx = sslContext(new ChainOnlyTrustManager(loadTrustManager(caFile)));
            } else if (insecureSkipVerify) {
                ctx = sslContext(new TrustAllManager());
            } else {
                reason = "未配置隧道 TLS 信任（netops.tunnel.ca-file），拒绝建立隧道";
            }
        } catch (IOException | GeneralSecurityException e) {
            reason = "隧道 TLS 信任配置无效：" + e.getMessage();
        }
        this.notReadyReason = reason;
        this.http = ctx == null ? null : HttpClient.newBuilder()
                .sslContext(ctx)
                .connectTimeout(connectTimeout)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    @Override
    public String notReadyReason() {
        return notReadyReason;
    }

    @Override
    public EdgeSyncResponse sync(InetSocketAddress address, String siteToken, Map<String, Object> request, Duration timeout)
            throws TunnelException {
        if (http == null) {
            throw new TunnelException(notReadyReason);
        }
        String host = address.getAddress() != null ? address.getAddress().getHostAddress() : address.getHostString();
        if (host.contains(":")) {
            host = "[" + host + "]";
        }
        URI uri = URI.create("https://" + host + ":" + address.getPort() + SYNC_PATH);
        byte[] body;
        try {
            body = mapper.writeValueAsBytes(request);
        } catch (IOException e) {
            throw new TunnelException("同步请求序列化失败：" + e.getMessage(), e);
        }
        HttpRequest req = HttpRequest.newBuilder(uri)
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header(HEADER_SITE_TOKEN, siteToken)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        HttpResponse<byte[]> resp;
        try {
            resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw new TunnelException("经隧道访问采集器失败：" + describe(e), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TunnelException("同步被中断", e);
        }
        JsonNode envelope;
        try {
            envelope = mapper.readTree(resp.body());
        } catch (IOException e) {
            throw new TunnelException("采集器应答不是合法 JSON（HTTP " + resp.statusCode() + "）", e);
        }
        String code = envelope == null ? null : envelope.path("code").asText(null);
        if (resp.statusCode() != 200 || !"OK".equals(code)) {
            String msg = envelope == null ? "" : envelope.path("message").asText("");
            if (resp.statusCode() == 401) {
                throw new TunnelException("采集器拒绝站点令牌（HTTP 401）：请核对 siteTokenRef 与采集器 collector.siteTokenRef 是否一致");
            }
            throw new TunnelException("采集器同步失败（HTTP " + resp.statusCode() + "，" + code + "）：" + msg);
        }
        try {
            return mapper.treeToValue(envelope.path("data"), EdgeSyncResponse.class);
        } catch (IOException e) {
            throw new TunnelException("采集器同步应答字段无法解析：" + e.getMessage(), e);
        }
    }

    private static String describe(IOException e) {
        String m = e.getMessage();
        Throwable c = e.getCause();
        if ((m == null || m.isBlank()) && c != null) {
            m = c.getMessage();
        }
        return e.getClass().getSimpleName() + (m == null || m.isBlank() ? "" : "（" + m + "）");
    }

    private static SSLContext sslContext(TrustManager tm) throws GeneralSecurityException {
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, new TrustManager[]{tm}, null);
        return ctx;
    }

    static X509TrustManager loadTrustManager(Path caFile) throws IOException, GeneralSecurityException {
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        Collection<? extends Certificate> certs;
        try (InputStream in = Files.newInputStream(caFile)) {
            certs = CertificateFactory.getInstance("X.509").generateCertificates(in);
        }
        if (certs.isEmpty()) {
            throw new CertificateException("CA 文件中没有证书：" + caFile);
        }
        int i = 0;
        for (Certificate c : certs) {
            ks.setCertificateEntry("ca-" + (i++), c);
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        for (TrustManager tm : tmf.getTrustManagers()) {
            if (tm instanceof X509TrustManager x) {
                return x;
            }
        }
        throw new GeneralSecurityException("无法创建 X509TrustManager");
    }

    /** 只校验证书链、不校验主机名（对端身份已由 SSH 主机指纹认证）。 */
    static final class ChainOnlyTrustManager extends X509ExtendedTrustManager {
        private final X509TrustManager delegate;

        ChainOnlyTrustManager(X509TrustManager delegate) {
            this.delegate = delegate;
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            delegate.checkServerTrusted(chain, authType);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
            delegate.checkServerTrusted(chain, authType);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
            delegate.checkServerTrusted(chain, authType);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            throw new CertificateException("不接受客户端证书");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
            throw new CertificateException("不接受客户端证书");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
            throw new CertificateException("不接受客户端证书");
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return delegate.getAcceptedIssuers();
        }
    }

    /** 仅开发联调使用：不校验采集器证书。 */
    static final class TrustAllManager extends X509ExtendedTrustManager {
        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            throw new CertificateException("不接受客户端证书");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
            throw new CertificateException("不接受客户端证书");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
            throw new CertificateException("不接受客户端证书");
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
