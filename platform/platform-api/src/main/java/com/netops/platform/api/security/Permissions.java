package com.netops.platform.api.security;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** 权限点常量（见 05 详细设计 7 节，与 sys_role.permissions 中的取值一致）。 */
public final class Permissions {

    public static final String DEVICE_READ = "device:read";
    public static final String DEVICE_WRITE = "device:write";
    public static final String TOPOLOGY_READ = "topology:read";
    public static final String TOPOLOGY_DESIGN = "topology:design";
    public static final String ALARM_READ = "alarm:read";
    public static final String ALARM_HANDLE = "alarm:handle";
    public static final String TOOLS_USE = "tools:use";
    public static final String SITE_MANAGE = "site:manage";
    public static final String USER_MANAGE = "user:manage";
    public static final String TOKEN_MANAGE = "token:manage";
    public static final String SETTING_MANAGE = "setting:manage";
    public static final String AUDIT_READ = "audit:read";

    /** 全部权限点。 */
    public static final Set<String> ALL = Set.of(DEVICE_READ, DEVICE_WRITE, TOPOLOGY_READ, TOPOLOGY_DESIGN,
            ALARM_READ, ALARM_HANDLE, TOOLS_USE, SITE_MANAGE, USER_MANAGE, TOKEN_MANAGE, SETTING_MANAGE, AUDIT_READ);

    /** 创建 API 令牌时未指定 scopes 的默认值：只读类权限。 */
    public static final List<String> DEFAULT_TOKEN_SCOPES = List.of(DEVICE_READ, TOPOLOGY_READ, ALARM_READ);

    private Permissions() {
    }

    /** 校验并规范化令牌 scopes：空则取默认只读权限；非法权限点抛出 IllegalArgumentException。 */
    public static List<String> normalizeTokenScopes(List<String> scopes) {
        if (scopes == null || scopes.isEmpty()) {
            return DEFAULT_TOKEN_SCOPES;
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String s : scopes) {
            String v = s == null ? "" : s.trim();
            if (!ALL.contains(v)) {
                throw new IllegalArgumentException("未知的权限点：" + s);
            }
            out.add(v);
        }
        return List.copyOf(out);
    }
}
