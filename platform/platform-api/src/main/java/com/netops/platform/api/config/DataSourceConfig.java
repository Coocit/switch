package com.netops.platform.api.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.sqlite.SQLiteDataSource;

/**
 * 数据源配置：SQLite 文件库位于 {@code <netops.data-dir>/netops.db}。
 *
 * <p>SQLite 只允许单写者，因此连接池上限固定为 1；开启 WAL（读写并发）、busy_timeout（锁等待）与外键约束。
 * 数据目录在数据源创建时自动建立，避免首次启动因目录不存在而失败。
 */
@Configuration
public class DataSourceConfig {

    private static final Logger log = LoggerFactory.getLogger(DataSourceConfig.class);

    @Bean
    public DataSource dataSource(org.springframework.core.env.Environment env) {
        String dataDir = env.getProperty("netops.data-dir", "./data");
        Path dir = Paths.get(dataDir).toAbsolutePath().normalize();
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new IllegalStateException("无法创建数据目录：" + dir, e);
        }
        Path dbFile = dir.resolve("netops.db");

        SQLiteDataSource sqlite = new SQLiteDataSource();
        sqlite.setUrl("jdbc:sqlite:" + dbFile);
        sqlite.setJournalMode("WAL");
        sqlite.setBusyTimeout(5000);
        sqlite.setEnforceForeignKeys(true);

        HikariConfig hikari = new HikariConfig();
        hikari.setPoolName("netops-sqlite");
        hikari.setDataSource(sqlite);
        hikari.setMaximumPoolSize(1);
        hikari.setMinimumIdle(1);
        hikari.setConnectionTimeout(10_000);
        log.info("SQLite 数据文件：{}", dbFile);
        return new HikariDataSource(hikari);
    }
}
