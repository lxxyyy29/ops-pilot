package com.opspilot.security;

import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebhookSignatureVerifierTest {

    private static final String SECRET = "webhook-unit-test-secret";

    private String sign(byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(body));
    }

    @Test
    void acceptsValidHexAndPrefixedSignature() throws Exception {
        WebhookSignatureVerifier verifier = new WebhookSignatureVerifier(true, SECRET);
        byte[] body = "{\"serviceName\":\"order-svc\"}".getBytes(StandardCharsets.UTF_8);
        String sig = sign(body);

        assertTrue(verifier.isValid(body, sig));
        assertTrue(verifier.isValid(body, "sha256=" + sig));
    }

    @Test
    void rejectsMissingOrWrongSignature() throws Exception {
        WebhookSignatureVerifier verifier = new WebhookSignatureVerifier(true, SECRET);
        byte[] body = "{\"serviceName\":\"order-svc\"}".getBytes(StandardCharsets.UTF_8);

        assertFalse(verifier.isValid(body, null));
        assertFalse(verifier.isValid(body, ""));
        assertFalse(verifier.isValid(body, "0000deadbeef"));
    }

    @Test
    void bypassesWhenDisabled() {
        WebhookSignatureVerifier verifier = new WebhookSignatureVerifier(false, "");
        assertTrue(verifier.isValid(new byte[0], null));
    }
}
