package com.netops.platform.api.security;

import com.netops.platform.core.security.CidrMatcher;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 登录 IP 名单校验（{@code sys_login_ip_rule} 表）。
 *
 * <p>规则：用户存在启用的专属规则时只按专属规则判定，否则按全局规则（user_id 为空）判定；
 * 没有任何启用规则时不限制。规则内容为 IPv4/IPv6 CIDR 或单个地址，只做字面量匹配。
 */
@Service
public class LoginIpService {

    private final JdbcTemplate jdbc;

    public LoginIpService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean isAllowed(String userId, String ip) {
        if (userId == null || ip == null || ip.isBlank()) {
            return false;
        }
        List<String> userRules = jdbc.query(
                "SELECT cidr FROM sys_login_ip_rule WHERE enabled = 1 AND user_id = ? ORDER BY created_at, id",
                (rs, i) -> rs.getString(1), userId);
        List<String> rules = userRules.isEmpty()
                ? jdbc.query("SELECT cidr FROM sys_login_ip_rule WHERE enabled = 1 AND user_id IS NULL ORDER BY created_at, id",
                (rs, i) -> rs.getString(1))
                : userRules;
        if (rules.isEmpty()) {
            return true;
        }
        for (String cidr : rules) {
            if (CidrMatcher.matches(cidr, ip)) {
                return true;
            }
        }
        return false;
    }
}
