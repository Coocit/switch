package com.netops.platform.core.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CommonTest {

    @Test
    void apiExceptionFactoriesMapToDocumentedStatusAndCodes() {
        assertApi(ApiException.validation("bad"), ErrorCodes.VALIDATION_FAILED, 400);
        assertApi(ApiException.unauthenticated("no auth"), ErrorCodes.UNAUTHENTICATED, 401);
        assertApi(ApiException.tokenInvalid("expired"), ErrorCodes.TOKEN_INVALID, 401);
        assertApi(ApiException.forbidden("denied"), ErrorCodes.FORBIDDEN, 403);
        assertApi(ApiException.ipNotAllowed("ip"), ErrorCodes.IP_NOT_ALLOWED, 403);
        assertApi(ApiException.siteOutOfScope("site"), ErrorCodes.SITE_OUT_OF_SCOPE, 403);
        assertApi(ApiException.notFound("missing"), ErrorCodes.NOT_FOUND, 404);
        assertApi(ApiException.conflict("dup"), ErrorCodes.CONFLICT, 409);
        assertApi(ApiException.internal("boom"), ErrorCodes.INTERNAL_ERROR, 500);

        ApiException limited = ApiException.rateLimited("slow down", 3);
        assertApi(limited, ErrorCodes.RATE_LIMITED, 429);
        assertEquals(3, limited.getRetryAfterSeconds());
        // Retry-After 至少为 1 秒
        assertEquals(1, ApiException.rateLimited("slow", 0).getRetryAfterSeconds());
        assertNull(ApiException.notFound("x").getRetryAfterSeconds());
    }

    private static void assertApi(ApiException ex, String code, int status) {
        assertEquals(code, ex.getCode());
        assertEquals(status, ex.getHttpStatus());
        assertTrue(ex.getMessage() != null && !ex.getMessage().isBlank());
    }

    @Test
    void idsHavePrefixAndEightHexCharsAndAreUnique() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 2000; i++) {
            String id = Ids.newId(Ids.DEVICE);
            assertTrue(id.matches("d-[0-9a-f]{8}"), id);
            assertTrue(seen.add(id), "ID 重复：" + id);
        }
        assertTrue(Ids.newId(Ids.SITE).startsWith("s-"));
        assertTrue(Ids.newId(Ids.JOB).startsWith("j-"));
        assertThrows(IllegalArgumentException.class, () -> Ids.newId(" "));
        assertThrows(IllegalArgumentException.class, () -> Ids.newId(null));
    }
}
