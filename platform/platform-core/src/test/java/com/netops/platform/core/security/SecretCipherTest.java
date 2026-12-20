package com.netops.platform.core.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;

class SecretCipherTest {

    private static final byte[] KEY = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);

    @Test
    void encryptThenDecryptRoundTrip() {
        SecretCipher cipher = new SecretCipher(KEY, 1);
        String plain = "snmp-v3-auth:管理员口令-AuthPriv-2025";
        String encrypted = cipher.encrypt(plain);
        assertNotEquals(plain, encrypted);
        assertFalse(encrypted.contains(plain));
        assertTrue(encrypted.startsWith("v1:1:"));
        assertEquals(plain, cipher.decrypt(encrypted));
    }

    @Test
    void emptyAndUnicodePlaintextRoundTrip() {
        SecretCipher cipher = new SecretCipher(KEY, 1);
        assertEquals("", cipher.decrypt(cipher.encrypt("")));
        String unicode = "密钥🔐— spécial characters \n\t \"quotes\"";
        assertEquals(unicode, cipher.decrypt(cipher.encrypt(unicode)));
    }

    @Test
    void samePlaintextProducesDifferentCiphertext() {
        SecretCipher cipher = new SecretCipher(KEY, 1);
        String a = cipher.encrypt("same-secret");
        String b = cipher.encrypt("same-secret");
        assertNotEquals(a, b);
        assertEquals("same-secret", cipher.decrypt(a));
        assertEquals("same-secret", cipher.decrypt(b));
    }

    @Test
    void tamperedCiphertextIsRejected() {
        SecretCipher cipher = new SecretCipher(KEY, 1);
        String encrypted = cipher.encrypt("secret-value");
        String[] parts = encrypted.split(":", 3);
        byte[] raw = Base64.getDecoder().decode(parts[2]);
        raw[raw.length - 1] ^= 0x01; // 篡改密文末尾（认证标签）
        String tampered = parts[0] + ":" + parts[1] + ":" + Base64.getEncoder().encodeToString(raw);
        SecretException ex = assertThrows(SecretException.class, () -> cipher.decrypt(tampered));
        assertEquals("密文校验失败", ex.getMessage());
    }

    @Test
    void wrongKeyIsRejected() {
        SecretCipher enc = new SecretCipher(KEY, 1);
        SecretCipher other = new SecretCipher("fedcba9876543210fedcba9876543210".getBytes(StandardCharsets.UTF_8), 1);
        String encrypted = enc.encrypt("secret-value");
        assertThrows(SecretException.class, () -> other.decrypt(encrypted));
    }

    @Test
    void keyVersionMismatchIsRejected() {
        SecretCipher v1 = new SecretCipher(KEY, 1);
        SecretCipher v2 = new SecretCipher(KEY, 2);
        String encrypted = v1.encrypt("secret-value");
        SecretException ex = assertThrows(SecretException.class, () -> v2.decrypt(encrypted));
        assertEquals("密钥版本不匹配", ex.getMessage());
        // 同密钥不同 kekVersion 的密文前缀不同
        assertTrue(v2.encrypt("secret-value").startsWith("v1:2:"));
    }

    @Test
    void malformedInputIsRejectedWithoutLeakingContent() {
        SecretCipher cipher = new SecretCipher(KEY, 1);
        for (String bad : new String[] {null, "", "   ", "plain-text", "v2:1:AAAA", "v1:x:AAAA", "v1:1:!!!", "v1:1:AAAA"}) {
            SecretException ex = assertThrows(SecretException.class, () -> cipher.decrypt(bad));
            assertFalse(ex.getMessage().contains("AAAA"));
        }
    }

    @Test
    void validatesKeyAndVersion() {
        assertThrows(IllegalArgumentException.class, () -> new SecretCipher(new byte[16], 1));
        assertThrows(IllegalArgumentException.class, () -> new SecretCipher(KEY, 0));
        assertThrows(IllegalArgumentException.class, () -> SecretCipher.fromBase64("not base64!!", 1));
        assertThrows(IllegalArgumentException.class, () -> SecretCipher.fromBase64(" ", 1));

        String generated = SecretCipher.generateKeyBase64();
        SecretCipher fromB64 = SecretCipher.fromBase64(generated, 1);
        assertEquals(1, fromB64.kekVersion());
        assertEquals("x", fromB64.decrypt(fromB64.encrypt("x")));
        assertNotEquals(generated, SecretCipher.generateKeyBase64());
    }
}
