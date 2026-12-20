package com.netops.platform.core.common;

import java.util.Objects;

/**
 * 业务异常：携带统一错误码与 HTTP 状态码，由接口层的全局异常处理器转换为统一响应。
 * 仅用于可预期的业务错误，不用于程序缺陷。
 */
public class ApiException extends RuntimeException {

    private final String code;
    private final int httpStatus;
    private final Integer retryAfterSeconds;

    public ApiException(String code, int httpStatus, String message) {
        this(code, httpStatus, message, null);
    }

    public ApiException(String code, int httpStatus, String message, Integer retryAfterSeconds) {
        super(Objects.requireNonNull(message, "message"));
        this.code = Objects.requireNonNull(code, "code");
        this.httpStatus = httpStatus;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public String getCode() {
        return code;
    }

    public int getHttpStatus() {
        return httpStatus;
    }

    /** 仅 429 限流响应携带；其余为 null。 */
    public Integer getRetryAfterSeconds() {
        return retryAfterSeconds;
    }

    public static ApiException validation(String message) {
        return new ApiException(ErrorCodes.VALIDATION_FAILED, 400, message);
    }

    public static ApiException unauthenticated(String message) {
        return new ApiException(ErrorCodes.UNAUTHENTICATED, 401, message);
    }

    public static ApiException tokenInvalid(String message) {
        return new ApiException(ErrorCodes.TOKEN_INVALID, 401, message);
    }

    public static ApiException forbidden(String message) {
        return new ApiException(ErrorCodes.FORBIDDEN, 403, message);
    }

    public static ApiException ipNotAllowed(String message) {
        return new ApiException(ErrorCodes.IP_NOT_ALLOWED, 403, message);
    }

    public static ApiException siteOutOfScope(String message) {
        return new ApiException(ErrorCodes.SITE_OUT_OF_SCOPE, 403, message);
    }

    public static ApiException notFound(String message) {
        return new ApiException(ErrorCodes.NOT_FOUND, 404, message);
    }

    public static ApiException conflict(String message) {
        return new ApiException(ErrorCodes.CONFLICT, 409, message);
    }

    public static ApiException rateLimited(String message, int retryAfterSeconds) {
        return new ApiException(ErrorCodes.RATE_LIMITED, 429, message, Math.max(1, retryAfterSeconds));
    }

    public static ApiException internal(String message) {
        return new ApiException(ErrorCodes.INTERNAL_ERROR, 500, message);
    }
}
