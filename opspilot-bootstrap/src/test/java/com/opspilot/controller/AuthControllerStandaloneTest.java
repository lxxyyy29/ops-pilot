package com.opspilot.controller;

import com.opspilot.common.exception.BizException;
import com.opspilot.common.model.Result;
import com.opspilot.security.JwtTokenService;
import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuthControllerStandaloneTest {

    private static final String TEST_SECRET = "opspilot-unit-test-secret-key-at-least-32-bytes";
    private final PasswordEncoder encoder = new BCryptPasswordEncoder();
    private final JwtTokenService jwt = new JwtTokenService(TEST_SECRET, 3600);

    @Test
    void standaloneRejectsBlankAndKnownDefaultWeakPasswords() {
        AuthController blank = new AuthController(
                jwt, encoder,
                "admin", "",
                "oncall-sre", "",
                "viewer", "",
                true
        );
        assertThrows(BizException.class, () -> blank.login(new AuthController.LoginRequest("admin", "admin123")));
        assertThrows(BizException.class, () -> blank.login(new AuthController.LoginRequest("oncall-sre", "sre123")));
        assertThrows(BizException.class, () -> blank.login(new AuthController.LoginRequest("viewer", "viewer123")));

        AuthController forcedWeak = new AuthController(
                jwt, encoder,
                "admin", "admin123",
                "oncall-sre", "sre123",
                "viewer", "viewer123",
                true
        );
        assertThrows(BizException.class, () -> forcedWeak.login(new AuthController.LoginRequest("admin", "admin123")));
        assertThrows(BizException.class, () -> forcedWeak.login(new AuthController.LoginRequest("oncall-sre", "sre123")));
        assertThrows(BizException.class, () -> forcedWeak.login(new AuthController.LoginRequest("viewer", "viewer123")));
    }

    @Test
    void standaloneAcceptsStrongRandomAdminPasswordOnly() {
        String randomPass = "9f4d8c2a1b7e6053d4f8a9c1b2e3f4a567890abcdef1234567890abcdef12345";
        AuthController controller = new AuthController(
                jwt, encoder,
                "admin", randomPass,
                "oncall-sre", "",
                "viewer", "",
                true
        );
        assertThrows(BizException.class, () -> controller.login(new AuthController.LoginRequest("admin", "admin123")));
        Result<AuthController.LoginResponse> res = controller.login(new AuthController.LoginRequest("admin", randomPass));
        assertEquals(0, res.code());
        assertEquals("ADMIN", res.data().role());
        Claims claims = jwt.parseAndVerify(res.data().token());
        assertEquals("admin", claims.getSubject());
        assertEquals("ADMIN", claims.get("role", String.class));
        assertTrue(res.data().expiresIn() > 0);
    }

    @Test
    void dockerModeKeepsRbacLoginUnchanged() {
        AuthController docker = new AuthController(
                jwt, encoder,
                "admin", "admin123",
                "oncall-sre", "sre123",
                "viewer", "viewer123",
                false
        );
        assertEquals("ADMIN", docker.login(new AuthController.LoginRequest("admin", "admin123")).data().role());
        assertEquals("ONCALL_SRE", docker.login(new AuthController.LoginRequest("oncall-sre", "sre123")).data().role());
        assertEquals("VIEWER", docker.login(new AuthController.LoginRequest("viewer", "viewer123")).data().role());
    }
}
