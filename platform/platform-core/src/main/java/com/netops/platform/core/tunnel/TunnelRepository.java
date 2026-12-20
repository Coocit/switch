package com.netops.platform.core.tunnel;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 读取需要由中心维护的隧道：未删除、已启用、accessMode = ssh_tunnel 且配置了 site_tunnel 的站点。
 */
@Component
public class TunnelRepository {

    private final JdbcTemplate jdbc;

    public TunnelRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<TunnelConfig> loadAll() {
        return jdbc.query("SELECT s.id AS site_id, s.code, t.id AS tunnel_id, t.direction, t.ssh_host, t.ssh_port, t.ssh_user, "
                        + "t.key_ref, t.host_key_fingerprint, t.local_bind, t.remote_forward, t.keepalive_interval_sec, "
                        + "t.keepalive_count_max, t.enabled, t.site_token_ref "
                        + "FROM site s JOIN site_tunnel t ON t.site_id = s.id "
                        + "WHERE s.deleted_at IS NULL AND s.status = 'enabled' AND s.access_mode = 'ssh_tunnel' "
                        + "ORDER BY s.code",
                (rs, i) -> new TunnelConfig(rs.getString("site_id"), rs.getString("code"), rs.getString("tunnel_id"),
                        rs.getString("direction"), rs.getString("ssh_host"), rs.getInt("ssh_port"), rs.getString("ssh_user"),
                        rs.getString("key_ref"), rs.getString("host_key_fingerprint"), rs.getString("local_bind"),
                        rs.getString("remote_forward"), rs.getInt("keepalive_interval_sec"), rs.getInt("keepalive_count_max"),
                        rs.getInt("enabled") != 0, rs.getString("site_token_ref")));
    }
}
