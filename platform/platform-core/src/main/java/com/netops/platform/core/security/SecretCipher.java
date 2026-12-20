package com.netops.platform.core.security;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Objects;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 凭据密文加解密（AES-256-GCM）。
 *
 * <p>密文格式：{@code v1:<kekVersion>:<base64(iv || ciphertext || tag)>}，其中 iv 为 12 字节随机数、tag 为 16 字节。
 * AAD 绑定格式版本与 KEK 版本，防止跨密钥版本重放。密钥（KEK）由部署环境注入，不落库、不进日志。
 */
public final class SecretCipher {

    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final String FORMAT_PREFIX = "v1";
    private static final int KEY_BYTES = 32;
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int TAG_BYTES = TAG_BITS / 8;

    private static final SecureRandom RANDOM = new SecureRandom();

    private final SecretKeySpec key;
    private final int kekVersion;

    public SecretCipher(byte[] key, int kekVersion) {
        Objects.requireNonNull(key, "key");
        if (key.length != KEY_BYTES) {
            throw new IllegalArgumentException("KEK 必须为 32 字节（AES-256）");
        }
        if (kekVersion <= 0) {
            throw new IllegalArgumentException("kekVersion 必须大于 0");
        }
        this.key = new SecretKeySpec(key.clone(), "AES");
        this.kekVersion = kekVersion;
    }

    public static SecretCipher fromBase64(String keyBase64, int kekVersion) {
        if (keyBase64 == null || keyBase64.isBlank()) {
            throw new IllegalArgumentException("KEK 不能为空");
        }
        final byte[] raw;
        try {
            raw = Base64.getDecoder().decode(keyBase64.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("KEK 不是合法的 Base64");
        }
        return new SecretCipher(raw, kekVersion);
    }

    /** 生成一个新的 32 字节随机 KEK（Base64 编码），用于部署初始化。 */
    public static String generateKeyBase64() {
        byte[] raw = new byte[KEY_BYTES];
        RANDOM.nextBytes(raw);
        return Base64.getEncoder().encodeToString(raw);
    }

    public int kekVersion() {
        return kekVersion;
    }

    public String encrypt(String plaintext) {
        Objects.requireNonNull(plaintext, "plaintext");
        byte[] iv = new byte[IV_BYTES];
        RANDOM.nextBytes(iv);
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(aad(kekVersion));
            byte[] sealed = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[IV_BYTES + sealed.length];
            System.arraycopy(iv, 0, out, 0, IV_BYTES);
            System.arraycopy(sealed, 0, out, IV_BYTES, sealed.length);
            return FORMAT_PREFIX + ":" + kekVersion + ":" + Base64.getEncoder().encodeToString(out);
        } catch (GeneralSecurityException e) {
            throw new SecretException("凭据加密失败", e);
        }
    }

    public String decrypt(String cipherText) {
        if (cipherText == null || cipherText.isBlank()) {
            throw new SecretException("密文为空");
        }
        String[] parts = cipherText.split(":", 3);
        if (parts.length != 3 || !FORMAT_PREFIX.equals(parts[0])) {
            throw new SecretException("密文格式无效");
        }
        final int version;
        final byte[] raw;
        try {
            version = Integer.parseInt(parts[1]);
            raw = Base64.getDecoder().decode(parts[2]);
        } catch (IllegalArgumentException e) {
            throw new SecretException("密文格式无效", e);
        }
        if (version != kekVersion) {
            throw new SecretException("密钥版本不匹配");
        }
        if (raw.length < IV_BYTES + TAG_BYTES) {
            throw new SecretException("密文格式无效");
        }
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, raw, 0, IV_BYTES));
            cipher.updateAAD(aad(kekVersion));
            byte[] plain = cipher.doFinal(raw, IV_BYTES, raw.length - IV_BYTES);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new SecretException("密文校验失败", e);
        }
    }

    private static byte[] aad(int kekVersion) {
        return ("netops-secret:v1:" + kekVersion).getBytes(StandardCharsets.UTF_8);
    }
}
