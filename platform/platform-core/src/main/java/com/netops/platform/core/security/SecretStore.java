package com.netops.platform.core.security;

import com.netops.platform.core.common.ApiException;
import com.netops.platform.core.common.Ids;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 中心侧密钥存储：以 {@code secret://<键>} 引用管理隧道私钥、站点令牌等凭据。
 *
 * <p>明文经 {@link SecretCipher}（AES-256-GCM）加密后写入 {@code secret_ref} 表；对外只暴露引用与更新时间，
 * 明文只在需要使用的瞬间由 {@link #resolve(String)} 解密，调用方不得写入日志或接口响应。
 * {@code cred://} 引用属于边缘端本地凭据映射，不在中心保存。
 */
@Component
public class SecretStore {

    /** 允许的引用格式：secret:// 后接 1–200 个字母、数字、点、下划线、连字符或斜杠。 */
    public static final Pattern REF_PATTERN = Pattern.compile("^secret://[A-Za-z0-9._/-]{1,200}$");
    /** 单个密钥明文上限（足以容纳 4096 位 RSA PEM 私钥）。 */
    public static final int MAX_VALUE_LENGTH = 16 * 1024;

    private final JdbcTemplate jdbc;
    private final SecretCipher cipher;
    private final Clock clock;

    public SecretStore(JdbcTemplate jdbc, SecretCipher cipher, Clock clock) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.clock = clock;
    }

    /** 引用摘要（不含明文与密文）。 */
    public record SecretInfo(String ref, int kekVersion, Long updatedAt) {
    }

    /** 校验并规范化引用；不合法时抛出校验异常。 */
    public static String normalizeRef(String ref) {
        String r = ref == null ? "" : ref.trim();
        if (!REF_PATTERN.matcher(r).matches() || r.contains("..") || r.endsWith("/")) {
            throw ApiException.validation("密钥引用格式应为 secret://<键>（字母、数字、. _ - /，不含 ..，长度不超过 200）");
        }
        return r;
    }

    /** 写入或覆盖密钥；返回写入后的摘要。 */
    public SecretInfo put(String ref, String value) {
        String r = normalizeRef(ref);
        if (value == null || value.isEmpty()) {
            throw ApiException.validation("密钥内容不能为空");
        }
        if (value.length() > MAX_VALUE_LENGTH) {
            throw ApiException.validation("密钥内容过长（上限 " + MAX_VALUE_LENGTH + " 个字符）");
        }
        long now = clock.millis();
        String encrypted = cipher.encrypt(value);
        int updated = jdbc.update("UPDATE secret_ref SET cipher_text = ?, kek_version = ?, updated_at = ? WHERE ref = ?",
                encrypted, cipher.kekVersion(), now, r);
        if (updated == 0) {
            jdbc.update("INSERT INTO secret_ref (id, ref, cipher_text, kek_version, updated_at) VALUES (?, ?, ?, ?, ?)",
                    Ids.newId(Ids.SECRET), r, encrypted, cipher.kekVersion(), now);
        }
        return new SecretInfo(r, cipher.kekVersion(), now);
    }

    /** 解密取回明文；引用不合法或不存在时返回空。 */
    public Optional<String> resolve(String ref) {
        if (ref == null || !REF_PATTERN.matcher(ref.trim()).matches()) {
            return Optional.empty();
        }
        List<String> rows = jdbc.query("SELECT cipher_text FROM secret_ref WHERE ref = ?", (rs, i) -> rs.getString(1), ref.trim());
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(cipher.decrypt(rows.get(0)));
    }

    /** 引用是否已保存。 */
    public boolean exists(String ref) {
        if (ref == null || !REF_PATTERN.matcher(ref.trim()).matches()) {
            return false;
        }
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM secret_ref WHERE ref = ?", Long.class, ref.trim());
        return n != null && n > 0;
    }

    /** 删除密钥；返回是否删除了记录。 */
    public boolean delete(String ref) {
        return jdbc.update("DELETE FROM secret_ref WHERE ref = ?", normalizeRef(ref)) > 0;
    }

    /** 列出全部引用（按引用排序，不含明文）。 */
    public List<SecretInfo> list() {
        return jdbc.query("SELECT ref, kek_version, updated_at FROM secret_ref ORDER BY ref",
                (rs, i) -> {
                    long updated = rs.getLong(3);
                    return new SecretInfo(rs.getString(1), rs.getInt(2), rs.wasNull() ? null : updated);
                });
    }
}
