package com.netops.platform.api.config;

import com.netops.platform.core.security.SecretCipher;
import com.netops.platform.api.security.JwtService;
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
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * 安全相关 Bean：KEK（凭据加密密钥）、JWT 签名密钥、密码编码器与系统时钟。
 *
 * <p>密钥优先来自部署环境注入（{@code NETOPS_KEK}、{@code NETOPS_JWT_SECRET}，Base64 编码的 32 字节随机数）；
 * 未注入时进入开发模式：在数据目录生成 {@code kek.key} / {@code jwt.key}（仅属主可读）并输出告警日志。
 * 密钥内容不写入日志。
 */
@Configuration
public class SecurityBeansConfig {

    private static final Logger log = LoggerFactory.getLogger(SecurityBeansConfig.class);

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public SecretCipher secretCipher(@Value("${netops.security.kek:}") String configuredKek,
                                     @Value("${netops.data-dir:./data}") String dataDir) {
        String kek = SecretFiles.loadOrCreate(dataDir, "kek.key", configuredKek, "NETOPS_KEK");
        return SecretCipher.fromBase64(kek, 1);
    }

    @Bean
    public JwtService jwtService(@Value("${netops.security.jwt-secret:}") String configuredSecret,
                                 @Value("${netops.data-dir:./data}") String dataDir,
                                 @Value("${netops.security.jwt-ttl-ms:28800000}") long ttlMs) {
        String secret = SecretFiles.loadOrCreate(dataDir, "jwt.key", configuredSecret, "NETOPS_JWT_SECRET");
        return new JwtService(secret, ttlMs);
    }

    /** 读取或生成开发模式密钥文件。 */
    static final class SecretFiles {

        private static final SecureRandom RANDOM = new SecureRandom();

        private SecretFiles() {
        }

        static String loadOrCreate(String dataDir, String fileName, String configured, String envName) {
            if (configured != null && !configured.isBlank()) {
                return configured.trim();
            }
            Path dir = Paths.get(dataDir).toAbsolutePath().normalize();
            Path file = dir.resolve(fileName);
            try {
                Files.createDirectories(dir);
                if (Files.isRegularFile(file)) {
                    String existing = Files.readString(file, StandardCharsets.UTF_8).trim();
                    if (!existing.isEmpty()) {
                        return existing;
                    }
                }
                byte[] raw = new byte[32];
                RANDOM.nextBytes(raw);
                String generated = Base64.getEncoder().encodeToString(raw);
                Files.writeString(file, generated + System.lineSeparator(), StandardCharsets.UTF_8);
                restrictToOwner(file);
                log.warn("未配置 {}，开发模式已生成密钥文件：{}（生产环境请通过环境变量注入密钥）", envName, file);
                return generated;
            } catch (IOException e) {
                throw new IllegalStateException("无法读取或生成密钥文件：" + file, e);
            }
        }

        private static void restrictToOwner(Path file) {
            try {
                if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
                }
            } catch (IOException | UnsupportedOperationException e) {
                log.debug("当前文件系统不支持设置 POSIX 权限，跳过：{}", file);
            }
        }
    }
}
