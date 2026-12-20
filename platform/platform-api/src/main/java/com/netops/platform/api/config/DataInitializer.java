package com.netops.platform.api.config;

import com.netops.platform.core.common.Ids;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * 启动初始化：库中没有任何用户时创建初始系统管理员 {@code admin}。
 *
 * <p>密码优先取 {@code NETOPS_ADMIN_PASSWORD}（至少 8 位）；未配置时随机生成并写入
 * {@code <netops.data-dir>/admin-initial-password.txt}（仅属主可读），日志只输出文件路径，不输出密码明文。
 */
@Component
public class DataInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DataInitializer.class);
    private static final String ADMIN_USERNAME = "admin";
    private static final int MIN_PASSWORD_LENGTH = 8;

    private final JdbcTemplate jdbc;
    private final PasswordEncoder encoder;
    private final Clock clock;
    private final String configuredPassword;
    private final String dataDir;

    public DataInitializer(JdbcTemplate jdbc, PasswordEncoder encoder, Clock clock,
                           @Value("${netops.admin-password:}") String configuredPassword,
                           @Value("${netops.data-dir:./data}") String dataDir) {
        this.jdbc = jdbc;
        this.encoder = encoder;
        this.clock = clock;
        this.configuredPassword = configuredPassword;
        this.dataDir = dataDir;
    }

    @Override
    public void run(ApplicationArguments args) throws IOException {
        Long users = jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Long.class);
        if (users != null && users > 0) {
            return;
        }
        long now = clock.millis();
        String password = configuredPassword == null ? "" : configuredPassword.trim();
        boolean generated = false;
        if (password.isEmpty()) {
            password = randomPassword();
            generated = true;
        } else if (password.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalStateException("NETOPS_ADMIN_PASSWORD 长度至少为 " + MIN_PASSWORD_LENGTH + " 位");
        }
        jdbc.update("INSERT INTO sys_user (id, username, password_hash, display_name, role_code, status, created_at, created_by) "
                        + "VALUES (?, ?, ?, ?, 'admin', 'active', ?, 'system')",
                Ids.newId(Ids.USER), ADMIN_USERNAME, encoder.encode(password), "系统管理员", now);
        if (generated) {
            Path dir = Paths.get(dataDir).toAbsolutePath().normalize();
            Files.createDirectories(dir);
            Path file = dir.resolve("admin-initial-password.txt");
            Files.writeString(file, password + System.lineSeparator(), StandardCharsets.UTF_8);
            try {
                if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
                }
            } catch (IOException | UnsupportedOperationException e) {
                log.debug("当前文件系统不支持设置 POSIX 权限，跳过：{}", file);
            }
            log.warn("未配置 NETOPS_ADMIN_PASSWORD，已创建初始管理员账号 {} 并生成随机密码，密码保存在文件：{}（日志不输出明文）",
                    ADMIN_USERNAME, file);
        } else {
            log.info("已创建初始管理员账号 {}（密码来自 NETOPS_ADMIN_PASSWORD）", ADMIN_USERNAME);
        }
    }

    private static String randomPassword() {
        byte[] raw = new byte[15];
        new SecureRandom().nextBytes(raw);
        String candidate = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        // 保证同时包含大小写字母与数字，满足常见口令复杂度要求
        return candidate + "aZ9";
    }
}
