package com.netops.platform.core.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.netops.platform.core.common.ApiException;
import com.netops.platform.core.support.TestDatabase;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

class SecretStoreTest {

    private static final long NOW = 1_800_000_000_000L;

    @TempDir
    Path dir;
    private JdbcTemplate jdbc;
    private SecretStore store;

    @BeforeEach
    void setUp() {
        jdbc = TestDatabase.open(dir, "secret.db");
        store = new SecretStore(jdbc, SecretCipher.fromBase64(SecretCipher.generateKeyBase64(), 1),
                Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));
    }

    @Test
    void putEncryptsAndResolveDecrypts() {
        String pem = "-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----\n";
        SecretStore.SecretInfo info = store.put(" secret://tunnels/SH-BROKER-01/key ", pem);
        assertEquals("secret://tunnels/SH-BROKER-01/key", info.ref());
        assertEquals(NOW, info.updatedAt());
        String stored = jdbc.queryForObject("SELECT cipher_text FROM secret_ref WHERE ref = ?", String.class, info.ref());
        assertNotEquals(pem, stored);
        assertFalse(stored.contains("PRIVATE KEY"), "库中不得保存明文");
        assertTrue(stored.startsWith("v1:1:"));
        assertEquals(Optional.of(pem), store.resolve("secret://tunnels/SH-BROKER-01/key"));
        assertTrue(store.exists("secret://tunnels/SH-BROKER-01/key"));
    }

    @Test
    void putOverwritesAndListHasNoValues() {
        store.put("secret://b/token", "v1");
        store.put("secret://a/token", "v2");
        store.put("secret://b/token", "v3");
        assertEquals(Optional.of("v3"), store.resolve("secret://b/token"));
        List<SecretStore.SecretInfo> list = store.list();
        assertEquals(List.of("secret://a/token", "secret://b/token"), list.stream().map(SecretStore.SecretInfo::ref).toList());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM secret_ref", Integer.class));
        assertFalse(list.toString().contains("v3"));
    }

    @Test
    void deleteAndMissing() {
        store.put("secret://x", "value");
        assertTrue(store.delete("secret://x"));
        assertFalse(store.delete("secret://x"));
        assertEquals(Optional.empty(), store.resolve("secret://x"));
        assertFalse(store.exists("secret://x"));
        assertEquals(Optional.empty(), store.resolve(null));
        assertEquals(Optional.empty(), store.resolve("cred://x"));
        assertFalse(store.exists("plain"));
    }

    @Test
    void rejectsInvalidRefsAndValues() {
        for (String bad : new String[]{null, "", "cred://snmp", "secret://", "secret://a b", "secret://../etc", "secret://a/",
                "secret://" + "a".repeat(201), "SECRET://a"}) {
            assertThrows(ApiException.class, () -> store.put(bad, "v"), "应拒绝引用：" + bad);
        }
        assertThrows(ApiException.class, () -> store.put("secret://a", ""));
        assertThrows(ApiException.class, () -> store.put("secret://a", null));
        assertThrows(ApiException.class, () -> store.put("secret://a", "x".repeat(SecretStore.MAX_VALUE_LENGTH + 1)));
        store.put("secret://a", "x".repeat(SecretStore.MAX_VALUE_LENGTH));
        assertThrows(ApiException.class, () -> store.delete("bad"));
    }

    @Test
    void wrongKekCannotDecrypt() {
        store.put("secret://k", "token-value");
        SecretStore other = new SecretStore(jdbc, SecretCipher.fromBase64(SecretCipher.generateKeyBase64(), 1), Clock.systemUTC());
        assertThrows(RuntimeException.class, () -> other.resolve("secret://k"));
    }
}
