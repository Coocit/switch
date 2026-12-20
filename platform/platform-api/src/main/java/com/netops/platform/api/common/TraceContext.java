package com.netops.platform.api.common;

/** 当前请求的链路追踪 ID（由 {@link TraceIdFilter} 写入，响应体与响应头 X-Trace-Id 共用）。 */
public final class TraceContext {

    private static final ThreadLocal<String> HOLDER = new ThreadLocal<>();

    private TraceContext() {
    }

    static void set(String traceId) {
        HOLDER.set(traceId);
    }

    static void clear() {
        HOLDER.remove();
    }

    /** 当前请求的 traceId；不在请求线程中时为 null。 */
    public static String traceId() {
        return HOLDER.get();
    }
}
