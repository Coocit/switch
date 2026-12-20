package com.netops.platform.api.security;

import com.netops.platform.core.common.ApiException;
import java.util.List;
import java.util.Optional;

/**
 * 请求级认证上下文（ThreadLocal，由 {@link AuthFilter} 写入与清理）。
 * 提供权限校验与站点范围校验：缺少权限返回 403 NOP-2101，站点越权返回 403 NOP-2103。
 */
public final class AuthContext {

    private static final ThreadLocal<AuthPrincipal> HOLDER = new ThreadLocal<>();

    private AuthContext() {
    }

    public static void set(AuthPrincipal principal) {
        HOLDER.set(principal);
    }

    public static void clear() {
        HOLDER.remove();
    }

    public static Optional<AuthPrincipal> current() {
        return Optional.ofNullable(HOLDER.get());
    }

    /** 必须已认证，否则 401。 */
    public static AuthPrincipal require() {
        AuthPrincipal p = HOLDER.get();
        if (p == null) {
            throw ApiException.unauthenticated("未登录或缺少访问令牌");
        }
        return p;
    }

    /** 必须拥有指定权限，否则 403 NOP-2101。 */
    public static AuthPrincipal requirePermission(String permission) {
        AuthPrincipal p = require();
        if (!p.hasPermission(permission)) {
            throw ApiException.forbidden("缺少权限：" + permission);
        }
        return p;
    }

    /** 必须有权访问指定站点，否则 403 NOP-2103。 */
    public static void requireSite(String siteId) {
        AuthPrincipal p = require();
        if (!p.canAccessSite(siteId)) {
            throw ApiException.siteOutOfScope("无权访问该站点数据");
        }
    }

    /**
     * 列表查询的站点过滤集合：系统管理员返回 null（不限制）；其他用户返回其可访问站点列表（可能为空，表示无可见数据）。
     */
    public static List<String> siteFilter() {
        AuthPrincipal p = require();
        return p.allSites() ? null : List.copyOf(p.siteIds());
    }
}
