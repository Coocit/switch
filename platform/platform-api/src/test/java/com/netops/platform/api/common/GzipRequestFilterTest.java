package com.netops.platform.api.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class GzipRequestFilterTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final GzipRequestFilter filter = new GzipRequestFilter(mapper);

    @AfterEach
    void clearTrace() {
        TraceContext.clear();
    }

    private static byte[] gzip(byte[] plain) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(plain);
        }
        return out.toByteArray();
    }

    private static MockHttpServletRequest gzipRequest(String path, byte[] compressed) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", path);
        req.setContentType("application/json");
        req.setContent(compressed);
        req.addHeader("Content-Encoding", "gzip");
        return req;
    }

    private static String body(HttpServletRequest req) throws IOException {
        return new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }

    @Test
    void gzipBodyIsDecompressedForInternalEndpoint() throws Exception {
        String json = "{\"results\":[{\"jobId\":\"j-1\",\"deviceId\":\"d-1\"}]}";
        MockHttpServletRequest req = gzipRequest("/internal/v1/results", gzip(json.getBytes(StandardCharsets.UTF_8)));
        MockHttpServletResponse resp = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, resp, chain);

        HttpServletRequest passed = (HttpServletRequest) chain.getRequest();
        assertEquals(json, body(passed));
        assertEquals(json.getBytes(StandardCharsets.UTF_8).length, passed.getContentLength());
        assertEquals(json.getBytes(StandardCharsets.UTF_8).length, passed.getContentLengthLong());
        // Content-Encoding 对外隐藏，其余头保持。
        assertNull(passed.getHeader("Content-Encoding"));
        assertEquals(Collections.emptyList(), Collections.list(passed.getHeaders("Content-Encoding")));
        assertFalse(Collections.list(passed.getHeaderNames()).stream().anyMatch("Content-Encoding"::equalsIgnoreCase));
        assertEquals("application/json", passed.getHeader("Content-Type"));
        assertEquals("application/json", passed.getContentType());
        // getReader 读取同一份解压内容（UTF-8）。
        try (BufferedReader reader = passed.getReader()) {
            assertEquals(json, reader.lines().reduce("", (a, b) -> a + b));
        }
        assertEquals(200, resp.getStatus());
        assertEquals("", resp.getContentAsString());
    }

    @Test
    void gzipSyncBodyWithUtf8IsDecompressed() throws Exception {
        String json = "{\"heartbeat\":{\"collectorId\":\"c-1\",\"version\":\"0.1.0-m0.3\"},\"results\":[],\"备注\":\"中文\"}";
        MockHttpServletRequest req = gzipRequest("/internal/v1/sync", gzip(json.getBytes(StandardCharsets.UTF_8)));
        MockHttpServletResponse resp = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, resp, chain);

        HttpServletRequest passed = (HttpServletRequest) chain.getRequest();
        assertEquals(json, body(passed));
        try (BufferedReader reader = passed.getReader()) {
            char[] buf = new char[256];
            int n = reader.read(buf);
            assertEquals(json, new String(buf, 0, n));
        }
        assertEquals(200, resp.getStatus());
    }

    @Test
    void nonGzipAndNonInternalRequestsPassThroughUnchanged() throws Exception {
        // 未带 Content-Encoding：原样传递。
        MockHttpServletRequest plain = new MockHttpServletRequest("POST", "/internal/v1/results");
        plain.setContentType("application/json");
        plain.setContent("{\"results\":[]}".getBytes(StandardCharsets.UTF_8));
        MockFilterChain chain1 = new MockFilterChain();
        filter.doFilter(plain, new MockHttpServletResponse(), chain1);
        assertSame(plain, chain1.getRequest());

        // 非内部路径即使带 gzip 也不解压。
        MockHttpServletRequest apiReq = gzipRequest("/api/v1/sites", gzip("{\"code\":\"S\"}".getBytes(StandardCharsets.UTF_8)));
        MockFilterChain chain2 = new MockFilterChain();
        filter.doFilter(apiReq, new MockHttpServletResponse(), chain2);
        assertSame(apiReq, chain2.getRequest());
        assertEquals("gzip", ((HttpServletRequest) chain2.getRequest()).getHeader("Content-Encoding"));

        // 其它 Content-Encoding（如 br）不处理。
        MockHttpServletRequest br = new MockHttpServletRequest("POST", "/internal/v1/results");
        br.addHeader("Content-Encoding", "br");
        br.setContent(new byte[] {1, 2, 3});
        MockFilterChain chain3 = new MockFilterChain();
        filter.doFilter(br, new MockHttpServletResponse(), chain3);
        assertSame(br, chain3.getRequest());
    }

    @Test
    void invalidGzipReturns400WithEnvelopeAndTraceId() throws Exception {
        TraceContext.set("trace-gzip-1");
        MockHttpServletRequest req = gzipRequest("/internal/v1/results", "not a gzip stream".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse resp = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, resp, chain);

        assertNull(chain.getRequest());
        assertEquals(400, resp.getStatus());
        assertTrue(resp.getContentType().startsWith("application/json"));
        JsonNode body = mapper.readTree(resp.getContentAsByteArray());
        assertEquals("NOP-1001", body.get("code").asText());
        assertEquals("请求体 gzip 解压失败", body.get("message").asText());
        assertTrue(body.get("data").isNull());
        assertEquals("trace-gzip-1", body.get("traceId").asText());
    }

    @Test
    void emptyGzipBodyReturns400() throws Exception {
        MockHttpServletRequest req = gzipRequest("/internal/v1/results", new byte[0]);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, resp, chain);

        assertNull(chain.getRequest());
        assertEquals(400, resp.getStatus());
        assertEquals("NOP-1001", mapper.readTree(resp.getContentAsByteArray()).get("code").asText());
    }

    @Test
    void truncatedGzipReturns400() throws Exception {
        byte[] full = gzip("{\"results\":[{\"jobId\":\"j-1\"}]}".getBytes(StandardCharsets.UTF_8));
        byte[] truncated = new byte[full.length / 2];
        System.arraycopy(full, 0, truncated, 0, truncated.length);
        MockHttpServletRequest req = gzipRequest("/internal/v1/results", truncated);
        MockHttpServletResponse resp = new MockHttpServletResponse();

        filter.doFilter(req, resp, new MockFilterChain());

        assertEquals(400, resp.getStatus());
        assertEquals("NOP-1001", mapper.readTree(resp.getContentAsByteArray()).get("code").asText());
    }

    @Test
    void compressedBodyOverLimitReturns413() throws Exception {
        byte[] tooBig = new byte[GzipRequestFilter.MAX_COMPRESSED_BYTES + 1];
        MockHttpServletRequest req = gzipRequest("/internal/v1/results", tooBig);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, resp, chain);

        assertNull(chain.getRequest());
        assertEquals(413, resp.getStatus());
        JsonNode body = mapper.readTree(resp.getContentAsByteArray());
        assertEquals("NOP-1001", body.get("code").asText());
        assertEquals("请求体过大", body.get("message").asText());
    }

    @Test
    void decompressedBodyOverLimitReturns413() throws Exception {
        // 压缩炸弹：16 MiB + 1 字节的零字节，压缩后仅约 16 KB。
        byte[] zeros = new byte[GzipRequestFilter.MAX_DECOMPRESSED_BYTES + 1];
        byte[] compressed = gzip(zeros);
        assertTrue(compressed.length < 64 * 1024, "测试前提：压缩后体积应远小于上限");
        MockHttpServletRequest req = gzipRequest("/internal/v1/results", compressed);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, resp, chain);

        assertNull(chain.getRequest());
        assertEquals(413, resp.getStatus());
        JsonNode body = mapper.readTree(resp.getContentAsByteArray());
        assertEquals("NOP-1001", body.get("code").asText());
        assertEquals("请求体解压后过大", body.get("message").asText());
    }

    @Test
    void decompressedBodyExactlyAtLimitIsAccepted() throws Exception {
        byte[] atLimit = new byte[GzipRequestFilter.MAX_DECOMPRESSED_BYTES];
        for (int i = 0; i < atLimit.length; i++) {
            atLimit[i] = ' ';
        }
        MockHttpServletRequest req = gzipRequest("/internal/v1/results", gzip(atLimit));
        MockHttpServletResponse resp = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, resp, chain);

        assertEquals(200, resp.getStatus());
        HttpServletRequest passed = (HttpServletRequest) chain.getRequest();
        assertEquals(atLimit.length, passed.getContentLength());
    }

    @Test
    void contentEncodingParsingIsCaseInsensitiveAndTokenized() {
        assertTrue(GzipRequestFilter.isGzip("gzip"));
        assertTrue(GzipRequestFilter.isGzip("GZIP"));
        assertTrue(GzipRequestFilter.isGzip(" gzip "));
        assertTrue(GzipRequestFilter.isGzip("x-gzip"));
        assertTrue(GzipRequestFilter.isGzip("deflate, gzip"));
        assertTrue(GzipRequestFilter.isGzip("gzip, br"));
        assertFalse(GzipRequestFilter.isGzip(null));
        assertFalse(GzipRequestFilter.isGzip(""));
        assertFalse(GzipRequestFilter.isGzip("   "));
        assertFalse(GzipRequestFilter.isGzip("br"));
        assertFalse(GzipRequestFilter.isGzip("deflate"));
        assertFalse(GzipRequestFilter.isGzip("notgzip"));
    }
}
