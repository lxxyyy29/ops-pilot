package com.opspilot.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * 告警 Webhook HMAC-SHA256 签名校验（请求头 X-OpsPilot-Signature）。
 */
@Component
public class WebhookSignatureVerifier {

    public static final String SIGNATURE_HEADER = "X-OpsPilot-Signature";
    private static final String HMAC_ALG = "HmacSHA256";

    private final boolean enabled;
    private final String secret;

    public WebhookSignatureVerifier(
            @Value("${opspilot.security.webhook.signature-enabled:true}") boolean enabled,
            @Value("${opspilot.security.webhook.secret:}") String secret) {
        this.enabled = enabled;
        this.secret = secret == null ? "" : secret.trim();
    }

    public boolean isValid(byte[] rawBody, String providedSignature) {
        if (!enabled) {
            return true;
        }
        if (secret.isEmpty() || providedSignature == null || providedSignature.isBlank()) {
            return false;
        }
        String normalized = providedSignature.trim();
        if (normalized.startsWith("sha256=")) {
            normalized = normalized.substring("sha256=".length());
        }
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_ALG));
            byte[] digest = mac.doFinal(rawBody == null ? new byte[0] : rawBody);
            String expectedHex = HexFormat.of().formatHex(digest);
            return MessageDigest.isEqual(
                    expectedHex.toLowerCase().getBytes(StandardCharsets.UTF_8),
                    normalized.toLowerCase().getBytes(StandardCharsets.UTF_8)
            );
        } catch (Exception ex) {
            return false;
        }
    }
}
