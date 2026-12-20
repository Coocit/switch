package com.netops.platform.api.common;

import com.netops.platform.core.common.ErrorCodes;

/**
 * 统一响应体：{@code { code, message, data, traceId }}（见 06 接口设计 1.2 节）。
 * 成功时 {@code code = "OK"}、{@code message = "success"}；失败时 {@code data = null}、{@code code = "NOP-xxxx"}。
 */
public record ApiResponse<T>(String code, String message, T data, String traceId) {

    public static <T> ApiResponse<T> ok(T data) {
        return new ApiResponse<>(ErrorCodes.OK, "success", data, TraceContext.traceId());
    }

    public static <T> ApiResponse<T> error(String code, String message) {
        return new ApiResponse<>(code, message, null, TraceContext.traceId());
    }
}
