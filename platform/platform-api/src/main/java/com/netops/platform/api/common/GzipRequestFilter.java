package com.netops.platform.api.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.netops.platform.core.common.ErrorCodes;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Locale;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 内部接口 gzip 请求体解压过滤器：边缘端（netops-edge）上报 {@code /internal/v1/results}、{@code /internal/v1/sync}
 * 时以 {@code Content-Encoding: gzip} 压缩请求体（见 06 接口设计 4 节）；本过滤器在进入控制器前解压，
 * 使控制器无需感知压缩。仅作用于 {@code /internal/v1/} 前缀，其它接口保持原样。
 *
 * <p>安全约束：
 * <ul>
 *   <li>压缩体与解压后体积均有上限，防止压缩炸弹（超限返回 413 NOP-1001）；</li>
 *   <li>非法 gzip 返回 400 NOP-1001；错误响应沿用统一信封并带当前 traceId；</li>
 *   <li>执行顺序在 {@link TraceIdFilter} 之后、{@code AuthFilter} 之前，解压失败也带有 traceId。</li>
 * </ul>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
public class GzipRequestFilter extends OncePerRequestFilter {

    /** 压缩请求体上限（8 MiB）：边缘端单批结果压缩前不超过 4 MiB，压缩后通常更小。 */
    public static final int MAX_COMPRESSED_BYTES = 8 * 1024 * 1024;
    /** 解压后请求体上限（16 MiB），防止压缩炸弹。 */
    public static final int MAX_DECOMPRESSED_BYTES = 16 * 1024 * 1024;

    private static final String INTERNAL_PREFIX = "/internal/v1/";
    private static final String CONTENT_ENCODING = HttpHeaders.CONTENT_ENCODING;

    private final ObjectMapper mapper;

    public GzipRequestFilter(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (path == null || !path.startsWith(INTERNAL_PREFIX)) {
            return true;
        }
        return !isGzip(request.getHeader(CONTENT_ENCODING));
    }

    /** 判断 Content-Encoding 是否包含 gzip（大小写不敏感，支持逗号分隔的多个编码）。 */
    static boolean isGzip(String contentEncoding) {
        if (contentEncoding == null || contentEncoding.isBlank()) {
            return false;
        }
        for (String token : contentEncoding.split(",")) {
            String t = token.trim().toLowerCase(Locale.ROOT);
            if (t.equals("gzip") || t.equals("x-gzip")) {
                return true;
            }
        }
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        byte[] compressed = readLimited(request.getInputStream(), MAX_COMPRESSED_BYTES);
        if (compressed == null) {
            writeError(response, HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE, "请求体过大");
            return;
        }
        byte[] plain;
        try {
            plain = gunzip(compressed, MAX_DECOMPRESSED_BYTES);
        } catch (DecompressedTooLargeException e) {
            writeError(response, HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE, "请求体解压后过大");
            return;
        } catch (IOException e) {
            writeError(response, HttpServletResponse.SC_BAD_REQUEST, "请求体 gzip 解压失败");
            return;
        }
        chain.doFilter(new GzipRequestWrapper(request, plain), response);
    }

    /** 读取不超过 limit 字节；超过时返回 null。 */
    private static byte[] readLimited(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(limit, 64 * 1024));
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > limit) {
                return null;
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static byte[] gunzip(byte[] compressed, int limit) throws IOException {
        if (compressed.length == 0) {
            throw new IOException("空的 gzip 请求体");
        }
        try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(Math.max(compressed.length * 2, 256), 64 * 1024));
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = gz.read(buf)) != -1) {
                total += n;
                if (total > limit) {
                    throw new DecompressedTooLargeException();
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private void writeError(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getOutputStream().write(mapper.writeValueAsBytes(ApiResponse.error(ErrorCodes.VALIDATION_FAILED, message)));
    }

    private static final class DecompressedTooLargeException extends IOException {
        private static final long serialVersionUID = 1L;

        DecompressedTooLargeException() {
            super("请求体解压后过大");
        }
    }

    /** 以解压后的字节替换请求体的包装器；Content-Encoding 头对外隐藏。 */
    static final class GzipRequestWrapper extends HttpServletRequestWrapper {

        private final byte[] body;

        GzipRequestWrapper(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream in = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public int read() {
                    return in.read();
                }

                @Override
                public int read(byte[] b, int off, int len) {
                    return in.read(b, off, len);
                }

                @Override
                public boolean isFinished() {
                    return in.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener readListener) {
                    throw new UnsupportedOperationException("不支持异步读取");
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            String enc = getCharacterEncoding();
            Charset cs = enc != null ? Charset.forName(enc) : StandardCharsets.UTF_8;
            return new BufferedReader(new InputStreamReader(getInputStream(), cs));
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }

        @Override
        public String getHeader(String name) {
            if (CONTENT_ENCODING.equalsIgnoreCase(name)) {
                return null;
            }
            return super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            if (CONTENT_ENCODING.equalsIgnoreCase(name)) {
                return Collections.emptyEnumeration();
            }
            return super.getHeaders(name);
        }

        @Override
        public Enumeration<String> getHeaderNames() {
            Set<String> names = new java.util.LinkedHashSet<>();
            Enumeration<String> origin = super.getHeaderNames();
            if (origin != null) {
                while (origin.hasMoreElements()) {
                    String n = origin.nextElement();
                    if (!CONTENT_ENCODING.equalsIgnoreCase(n)) {
                        names.add(n);
                    }
                }
            }
            return Collections.enumeration(names);
        }
    }
}
