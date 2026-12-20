package com.opspilot.notify;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/**
 * 通知渠道密钥加密（AES-256-GCM）与常量时间签名校验工具。
 * 数据库中只落 v1:<base64(iv12 + ciphertext)>，绝不保存明文密钥。
 */
@Component
public class NotifyCrypto {

    private static final String PREFIX = "v1:";
    private static final int IV_LEN = 12;
    private static final int TAG_BITS = 128;
    private static final long MAX_SKEW_SECONDS = 300L;

    private final byte[] aesKey;
    private final SecureRandom random = new SecureRandom();

    public NotifyCrypto(
            @Value("${opspilot.notify.encryption-key:}") String dedicatedKey,
            @Value("${opspilot.security.jwt.secret:dev-only-change-me-to-at-least-32-bytes-secret}") String fallbackJwtSecret) {
        String material = (dedicatedKey != null && !dedicatedKey.isBlank()) ? dedicatedKey.trim() : fallbackJwtSecret;
        this.aesKey = sha256Bytes(material);
    }

    public String encrypt(String plaintext) {
        if (plaintext == null || plaintext.isBlank()) {
            return null;
        }
        try {
            byte[] iv = new byte[IV_LEN];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(aesKey, "AES"), new GCMParameterSpec(TAG_BITS, iv));
            byte[] ct = cipher.doFinal(plaintext.trim().getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(ct, 0, combined, iv.length, ct.length);
            return PREFIX + Base64.getEncoder().encodeToString(combined);
        } catch (Exception ex) {
            throw new IllegalStateException("通知渠道密钥加密失败", ex);
        }
    }

    public String decrypt(String ciphertext) {
        if (ciphertext == null || ciphertext.isBlank()) {
            return null;
        }
        if (!ciphertext.startsWith(PREFIX)) {
            return ciphertext;
        }
        try {
            byte[] combined = Base64.getDecoder().decode(ciphertext.substring(PREFIX.length()));
            byte[] iv = new byte[IV_LEN];
            byte[] ct = new byte[combined.length - IV_LEN];
            System.arraycopy(combined, 0, iv, 0, IV_LEN);
            System.arraycopy(combined, IV_LEN, ct, 0, ct.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(aesKey, "AES"), new GCMParameterSpec(TAG_BITS, iv));
            return new String(cipher.doFinal(ct), StandardCharsets.UTF_8);
        } catch (Exception ex) {
            throw new IllegalStateException("通知渠道密钥解密失败（加密主密钥可能已变更）", ex);
        }
    }

    public static byte[] hmacSha256(String key, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ex) {
            throw new IllegalStateException("HMAC-SHA256 计算失败", ex);
        }
    }

    public static String hmacSha256Hex(String key, String message) {
        return HexFormat.of().formatHex(hmacSha256(key, message));
    }

    public static String hmacSha256Base64(String key, String message) {
        return Base64.getEncoder().encodeToString(hmacSha256(key, message));
    }

    public static String sha256Hex(String input) {
        return HexFormat.of().formatHex(sha256Bytes(input));
    }

    public static byte[] sha256Bytes(String input) {
        try {
            return MessageDigest.getInstance("SHA-256")
                    .digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    public static boolean safeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8)
        );
    }

    public static boolean isTimestampFresh(String tsRaw, long nowEpochMillis) {
        if (tsRaw == null || tsRaw.isBlank()) {
            return false;
        }
        try {
            long parsed = Long.parseLong(tsRaw.trim());
            long tsSeconds = parsed > 1_000_000_000_000L ? parsed / 1000L : parsed;
            long nowSeconds = nowEpochMillis / 1000L;
            return Math.abs(nowSeconds - tsSeconds) <= MAX_SKEW_SECONDS;
        } catch (NumberFormatException ex) {
            return false;
        }
    }

    public static String maskWebhookUrl(String url) {
        if (url == null || url.isBlank()) {
            return "";
        }
        int q = url.indexOf('?');
        String clean = q >= 0 ? url.substring(0, q) : url;
        int schemeEnd = clean.indexOf("://");
        int pathStart = schemeEnd >= 0 ? clean.indexOf('/', schemeEnd + 3) : clean.indexOf('/');
        if (pathStart < 0) {
            return clean;
        }
        String origin = clean.substring(0, pathStart);
        String tail = clean.length() - pathStart > 6 ? clean.substring(clean.length() - 4) : "****";
        return origin + "/****" + tail + (q >= 0 ? "?****" : "");
    }
}
