package com.netops.platform.api.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.netops.platform.api.security.AuthPrincipal;
import com.netops.platform.api.security.Permissions;
import com.netops.platform.core.common.ApiException;
import com.netops.platform.core.common.ErrorCodes;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ApiCommonTest {

    @Test
    void ipLiteralAcceptsValidAddressesAndRejectsInvalidOnes() {
        assertTrue(IpLiteral.isValid("10.0.0.1"));
        assertTrue(IpLiteral.isValid("255.255.255.255"));
        assertTrue(IpLiteral.isValid(" 192.168.1.10 "));
        assertTrue(IpLiteral.isValid("2001:db8::1"));
        assertTrue(IpLiteral.isValid("::1"));
        assertTrue(IpLiteral.isValid("fe80::1"));
        assertTrue(IpLiteral.isValid("2001:0db8:0000:0000:0000:0000:0000:0001"));

        assertFalse(IpLiteral.isValid(null));
        assertFalse(IpLiteral.isValid(""));
        assertFalse(IpLiteral.isValid("256.0.0.1"));
        assertFalse(IpLiteral.isValid("999.1.1.1"));
        assertFalse(IpLiteral.isValid("10.0.0"));
        assertFalse(IpLiteral.isValid("1.2.3.4.5"));
        assertFalse(IpLiteral.isValid("abc"));
        assertFalse(IpLiteral.isValid("example.com"));
        assertFalse(IpLiteral.isValid("2001:db8::1::2"));
        assertFalse(IpLiteral.isValid("12345::1"));
        assertFalse(IpLiteral.isValid("1:2:3:4:5:6:7"));
        assertFalse(IpLiteral.isValid("gggg::1"));
        assertFalse(IpLiteral.isValid("fe80::1%eth0"));
    }

    @Test
    void validateHelpersThrowValidationException() {
        assertEquals("abc", Validate.text("  abc  ", "name", 10));
        assertEquals("ab", Validate.optional(" ab ", "name", 10));
        assertNull(Validate.optional("   ", "name", 10));
        assertNull(Validate.optional(null, "name", 10));
        assertEquals(5, Validate.intRange(null, "n", 1, 10, 5));
        assertEquals(10, Validate.intRange(10, "n", 1, 10, 5));
        assertEquals(1, Validate.page(null));
        assertEquals(20, Validate.size(null));

        assertValidation(() -> Validate.text(null, "name", 10), "name");
        assertValidation(() -> Validate.text("   ", "name", 10), "name");
        assertValidation(() -> Validate.text("12345678901", "name", 10), "name");
        assertValidation(() -> Validate.optional("12345678901", "name", 10), "name");
        assertValidation(() -> Validate.intRange(0, "n", 1, 10, 5), "n");
        assertValidation(() -> Validate.intRange(11, "n", 1, 10, 5), "n");
        assertValidation(() -> Validate.page(0), "page");
        assertValidation(() -> Validate.size(201), "size");
        assertValidation(() -> Validate.oneOf("x", "mode", Set.of("a", "b")), "mode");
        assertValidation(() -> Validate.oneOf(null, "mode", Set.of("a", "b")), "mode");
        assertEquals("a", Validate.oneOf("a", "mode", Set.of("a", "b")));
    }

    @Test
    void permissionsAndPrincipalBehaveAsExpected() {
        assertEquals(List.of("device:read", "topology:read", "alarm:read"), Permissions.normalizeTokenScopes(null));
        assertEquals(List.of("device:read", "topology:read", "alarm:read"), Permissions.normalizeTokenScopes(List.of()));
        assertEquals(List.of("alarm:read", "device:write"),
                Permissions.normalizeTokenScopes(List.of(" alarm:read ", "device:write", "alarm:read")));
        assertThrows(IllegalArgumentException.class, () -> Permissions.normalizeTokenScopes(List.of("root:all")));
        assertThrows(IllegalArgumentException.class, () -> Permissions.normalizeTokenScopes(List.of("  ")));

        AuthPrincipal user = new AuthPrincipal("u-1", "alice", "爱丽丝", "operator", "运维人员",
                Set.of(Permissions.ALARM_HANDLE), Set.of("s-1"), false, null, "jwt");
        assertEquals("u-1", user.actorId());
        assertTrue(user.hasPermission(Permissions.ALARM_HANDLE));
        assertFalse(user.hasPermission(Permissions.DEVICE_WRITE));
        assertTrue(user.canAccessSite("s-1"));
        assertFalse(user.canAccessSite("s-2"));
        assertFalse(user.canAccessSite(null));

        AuthPrincipal token = new AuthPrincipal(null, "token:ci", "ci", "api_token", "API 令牌",
                Set.of(Permissions.DEVICE_READ), Set.of(), true, "t-9", "api_token");
        assertEquals("token:t-9", token.actorId());
        assertTrue(token.canAccessSite("any-site"));
    }

    @Test
    void traceIdFormatAndApiResponse() {
        String a = TraceIdFilter.generate();
        String b = TraceIdFilter.generate();
        assertTrue(a.matches("[0-9a-f]{16}"), a);
        assertFalse(a.equals(b));
        ApiResponse<String> ok = ApiResponse.ok("x");
        assertEquals(ErrorCodes.OK, ok.code());
        assertEquals("success", ok.message());
        assertEquals("x", ok.data());
        ApiResponse<Void> err = ApiResponse.error(ErrorCodes.NOT_FOUND, "不存在");
        assertEquals(ErrorCodes.NOT_FOUND, err.code());
        assertNull(err.data());
    }

    private static void assertValidation(Runnable action, String fieldName) {
        ApiException ex = assertThrows(ApiException.class, action::run);
        assertEquals(ErrorCodes.VALIDATION_FAILED, ex.getCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains(fieldName), ex.getMessage());
    }
}
