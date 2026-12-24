package com.opspilot.project.probe.stack;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 通用日志时间戳解析与新鲜度判断工具：
 * 兼容 ISO-8601 前缀、JSON 字段（@timestamp/timestamp/time/ts，支持 ISO 或 10/13 位 epoch）
 * 以及 "exception at <epoch>" 异常头。
 */
public final class LogTimestampParser {

    private static final Pattern LEADING_ISO = Pattern.compile(
            "^(\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d{1,9})?(?:Z|[+-]\\d{2}:?\\d{2})?)(?:\\s|$)"
    );
    private static final Pattern JSON_STR_TS = Pattern.compile(
            "\"(?:@timestamp|timestamp|time|ts)\"\\s*:\\s*\"([^\"]+)\""
    );
    private static final Pattern JSON_NUM_TS = Pattern.compile(
            "\"(?:@timestamp|timestamp|time|ts)\"\\s*:\\s*(\\d{10,13})(?:\\.\\d+)?\\b"
    );
    private static final Pattern EXCEPTION_AT_EPOCH = Pattern.compile(
            "(?i)\\bexception\\s+at\\s+(\\d{10,13})\\b"
    );
    private static final DateTimeFormatter SPACE_LOCAL_DT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss[.SSSSSSSSS][.SSSSSS][.SSS]");

    private LogTimestampParser() {
    }

    public static Instant extractTimestamp(String line) {
        if (line == null || line.isBlank()) {
            return null;
        }
        String trimmed = line.trim();

        Matcher leading = LEADING_ISO.matcher(trimmed);
        if (leading.find()) {
            Instant parsed = parseIsoFlexible(leading.group(1));
            if (parsed != null) {
                return parsed;
            }
        }

        Matcher jsonStr = JSON_STR_TS.matcher(trimmed);
        if (jsonStr.find()) {
            Instant parsed = parseIsoFlexible(jsonStr.group(1).trim());
            if (parsed != null) {
                return parsed;
            }
            Instant epoch = parseEpochFlexible(jsonStr.group(1).trim());
            if (epoch != null) {
                return epoch;
            }
        }

        Matcher jsonNum = JSON_NUM_TS.matcher(trimmed);
        if (jsonNum.find()) {
            Instant parsed = parseEpochFlexible(jsonNum.group(1));
            if (parsed != null) {
                return parsed;
            }
        }

        Matcher excAt = EXCEPTION_AT_EPOCH.matcher(trimmed);
        if (excAt.find()) {
            return parseEpochFlexible(excAt.group(1));
        }

        return null;
    }

    public static Instant parseIsoFlexible(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim();
        try {
            return Instant.parse(s);
        } catch (Exception ignored) {
        }
        try {
            return OffsetDateTime.parse(s).toInstant();
        } catch (Exception ignored) {
        }
        try {
            String normalized = s.replace('T', ' ');
            return LocalDateTime.parse(normalized, SPACE_LOCAL_DT).toInstant(ZoneOffset.UTC);
        } catch (Exception ignored) {
        }
        return null;
    }

    public static Instant parseEpochFlexible(String raw) {
        if (raw == null || !raw.matches("^\\d{10,13}$")) {
            return null;
        }
        try {
            long val = Long.parseLong(raw);
            return raw.length() >= 13 ? Instant.ofEpochMilli(val) : Instant.ofEpochSecond(val);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public static boolean isStale(Instant timestamp, Instant referenceNow, Duration maxAge) {
        if (timestamp == null || referenceNow == null || maxAge == null) {
            return false;
        }
        return timestamp.isBefore(referenceNow.minus(maxAge));
    }
}
