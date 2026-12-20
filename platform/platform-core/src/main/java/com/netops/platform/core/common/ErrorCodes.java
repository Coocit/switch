package com.netops.platform.core.common;

/**
 * 对外统一错误码（见 06 接口设计说明书 1.3 节）。
 * 成功为 {@code OK}，失败为 {@code NOP-xxxx}。
 */
public final class ErrorCodes {

    public static final String OK = "OK";

    /** 参数校验失败（HTTP 400）。 */
    public static final String VALIDATION_FAILED = "NOP-1001";
    /** 未认证（HTTP 401）。 */
    public static final String UNAUTHENTICATED = "NOP-2001";
    /** 令牌无效或过期（HTTP 401）。 */
    public static final String TOKEN_INVALID = "NOP-2002";
    /** 无权限（HTTP 403）。 */
    public static final String FORBIDDEN = "NOP-2101";
    /** 不在登录 IP 名单（HTTP 403）。 */
    public static final String IP_NOT_ALLOWED = "NOP-2102";
    /** 超出站点数据范围（HTTP 403）。 */
    public static final String SITE_OUT_OF_SCOPE = "NOP-2103";
    /** 对象不存在（HTTP 404）。 */
    public static final String NOT_FOUND = "NOP-3001";
    /** 资源冲突（HTTP 409）。 */
    public static final String CONFLICT = "NOP-3101";
    /** 触发限流（HTTP 429，附 Retry-After）。 */
    public static final String RATE_LIMITED = "NOP-4001";
    /** 服务内部错误（HTTP 500）。 */
    public static final String INTERNAL_ERROR = "NOP-5000";

    private ErrorCodes() {
    }
}
