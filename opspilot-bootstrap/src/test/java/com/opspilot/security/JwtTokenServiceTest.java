package com.opspilot.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JwtTokenServiceTest {

    private static final String VALID_SECRET = "opspilot-unit-test-secret-key-at-least-32-bytes";

    @Test
    void issueAndVerifyRoundTrip() {
        JwtTokenService service = new JwtTokenService(VALID_SECRET, 3600);
        String token = service.issueToken("oncall-sre", "ONCALL_SRE");

        Claims claims = service.parseAndVerify(token);
        assertEquals("oncall-sre", claims.getSubject());
        assertEquals("ONCALL_SRE", claims.get("role", String.class));
        assertTrue(claims.getExpiration().after(claims.getIssuedAt()));
    }

    @Test
    void rejectsTamperedToken() {
        JwtTokenService service = new JwtTokenService(VALID_SECRET, 3600);
        String token = service.issueToken("admin", "ADMIN");
        String tampered = token.substring(0, token.length() - 2) + "aa";

        assertThrows(JwtException.class, () -> service.parseAndVerify(tampered));
    }

    @Test
    void rejectsExpiredToken() {
        JwtTokenService service = new JwtTokenService(VALID_SECRET, -10);
        String token = service.issueToken("viewer", "VIEWER");

        assertThrows(JwtException.class, () -> service.parseAndVerify(token));
    }

    @Test
    void rejectsShortSecret() {
        assertThrows(IllegalStateException.class, () -> new JwtTokenService("too-short", 3600));
    }
}
