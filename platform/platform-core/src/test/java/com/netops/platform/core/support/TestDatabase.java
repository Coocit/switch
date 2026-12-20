package com.netops.platform.core.support;

import java.nio.file.Path;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * 测试用 SQLite 数据库：对临时目录中的新库执行全部迁移，返回 JdbcTemplate。
 */
public final class TestDatabase {

    private TestDatabase() {
    }

    public static JdbcTemplate open(Path dir, String fileName) {
        String url = "jdbc:sqlite:" + dir.resolve(fileName).toAbsolutePath();
        Flyway.configure().dataSource(url, null, null).locations("classpath:db/migration").load().migrate();
        return new JdbcTemplate(new DriverManagerDataSource(url));
    }

    public static void insertSite(JdbcTemplate jdbc, String id, String code, String accessMode) {
        jdbc.update("INSERT INTO site (id, code, name, access_mode, created_at) VALUES (?, ?, ?, ?, 0)",
                id, code, "站点-" + code, accessMode);
    }

    public static void insertDevice(JdbcTemplate jdbc, String id, String siteId, String name, String ip,
                                    String model, String profileCode) {
        jdbc.update("INSERT INTO device (id, site_id, name, mgmt_ip, model, profile_code, created_at) VALUES (?, ?, ?, ?, ?, ?, 0)",
                id, siteId, name, ip, model, profileCode);
    }
}
