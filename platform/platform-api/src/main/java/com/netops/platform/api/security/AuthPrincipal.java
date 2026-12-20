package com.netops.platform.api.security;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 当前请求的认证主体（登录用户或 API 令牌）。
 *
 * @param userId      用户 ID；API 令牌认证时为 null
 * @param username    用户名（API 令牌为 {@code token:<名称>}）
 * @param displayName 显示名称
 * @param roleCode    角色编码（API 令牌为 {@code api_token}）
 * @param roleName    角色名称
 * @param permissions 权限点集合
 * @param siteIds     可访问站点集合（allSites 为 true 时不限制）
 * @param allSites    是否可访问全部站点（系统管理员）
 * @param tokenId     API 令牌 ID；JWT 认证时为 null
 * @param authType    认证方式：{@code jwt} 或 {@code api_token}
 */
public record AuthPrincipal(String userId, String username, String displayName, String roleCode, String roleName,
                            Set<String> permissions, Set<String> siteIds, boolean allSites, String tokenId,
                            String authType) {

    public AuthPrincipal {
        permissions = permissions == null ? Set.of() : Collections.unmodifiableSet(new LinkedHashSet<>(permissions));
        siteIds = siteIds == null ? Set.of() : Collections.unmodifiableSet(new LinkedHashSet<>(siteIds));
    }

    public boolean hasPermission(String permission) {
        return permissions.contains(permission);
    }

    public boolean canAccessSite(String siteId) {
        return allSites || (siteId != null && siteIds.contains(siteId));
    }

    /** 审计记录使用的操作人标识：用户 ID，API 令牌为 {@code token:<id>}。 */
    public String actorId() {
        return userId != null ? userId : "token:" + tokenId;
    }
}
