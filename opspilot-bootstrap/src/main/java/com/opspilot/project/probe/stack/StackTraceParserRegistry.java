package com.opspilot.project.probe.stack;

import com.opspilot.common.spi.ProjectProbePort.RootExceptionEvidence;
import org.springframework.stereotype.Component;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 多语言堆栈解析注册中心（SPI 调度 + 通用 ERROR 块兜底 + UTF-16/UTF-8/GB18030 安全解码）
 */
@Component
public class StackTraceParserRegistry {

    private final List<StackTraceParser> parsers;

    public StackTraceParserRegistry(List<StackTraceParser> parsers) {
        this.parsers = parsers != null ? List.copyOf(parsers) : List.of();
    }

    public List<RootExceptionEvidence> parse(
            String content,
            String sourceName,
            String sourceType,
            String basePackage,
            int maxBlocks) {
        if (content == null || content.isBlank()) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(maxBlocks, 20));
        List<RootExceptionEvidence> collected = new ArrayList<>();

        for (StackTraceParser parser : parsers) {
            if (collected.size() >= safeLimit) break;
            if (parser.supports(content)) {
                List<RootExceptionEvidence> found = parser.extract(
                        content, sourceName, sourceType, basePackage, safeLimit - collected.size());
                collected.addAll(found);
            }
        }

        // 若未命中结构化语言堆栈，则用去噪后的通用 ERROR 块兜底
        if (collected.isEmpty()) {
            collected.addAll(extractGenericErrors(content, sourceName, sourceType, Math.min(safeLimit, 5)));
        }
        return collected;
    }

    /**
     * 兼容 Windows UTF-16LE/BE、UTF-8 与 GB18030 的安全日志字节解码器
     */
    public static String decodeBytesSafely(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return "";
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE);
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException ignored) {
            Charset gb = Charset.isSupported("GB18030") ? Charset.forName("GB18030") : Charset.defaultCharset();
            return new String(bytes, gb);
        }
    }

    private List<RootExceptionEvidence> extractGenericErrors(
            String content,
            String sourceName,
            String sourceType,
            int maxBlocks) {
        String[] lines = content.split("\\R");
        List<RootExceptionEvidence> results = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        for (int i = lines.length - 1; i >= 0 && results.size() < maxBlocks; i--) {
            String trimmed = lines[i].trim();
            if (trimmed.isEmpty()) continue;
            if (trimmed.equals("[ERROR]")
                    || trimmed.startsWith("[ERROR] [Help ")
                    || trimmed.startsWith("[ERROR] For more information")
                    || trimmed.startsWith("[ERROR] Re-run Maven")
                    || trimmed.startsWith("[ERROR] To see the full stack trace")) {
                continue;
            }
            boolean isErrorLine;
            if (trimmed.startsWith("{")) {
                String jsonLevel = extractJsonLevel(trimmed);
                if (jsonLevel != null && !jsonLevel.isBlank()) {
                    String lvl = jsonLevel.trim().toUpperCase(Locale.ROOT);
                    isErrorLine = "ERROR".equals(lvl) || "FATAL".equals(lvl)
                            || "CRITICAL".equals(lvl) || "ERR".equals(lvl);
                } else {
                    String upper = trimmed.toUpperCase(Locale.ROOT);
                    isErrorLine = upper.contains(" ERROR ") || upper.contains("FATAL");
                }
            } else {
                String plainLevel = extractPlainLeadingLevel(trimmed);
                if (plainLevel != null) {
                    isErrorLine = "ERROR".equals(plainLevel) || "FATAL".equals(plainLevel)
                            || "CRITICAL".equals(plainLevel) || "ERR".equals(plainLevel);
                } else {
                    String upper = trimmed.toUpperCase(Locale.ROOT);
                    isErrorLine = upper.contains(" ERROR ") || upper.startsWith("[ERROR]")
                            || upper.contains("FATAL") || upper.contains("FAILED TO ");
                }
            }
            if (isErrorLine) {
                java.time.Instant ts = LogTimestampParser.extractTimestamp(trimmed);
                String safeLine = trimmed.length() > 300 ? trimmed.substring(0, 300) + "..." : trimmed;
                if (seen.add(safeLine)) {
                    results.add(new RootExceptionEvidence(
                            sourceName, sourceType, "GENERIC", "LogError", safeLine,
                            null, null, null, List.of(), safeLine, ts != null ? ts.toString() : null
                    ));
                }
            }
        }
        return results;
    }

    private static String extractJsonLevel(String jsonLine) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"(?:level|severity|severityText)\"\\s*:\\s*\"([^\"]+)\"")
                .matcher(jsonLine);
        return m.find() ? m.group(1) : null;
    }

    private static String extractPlainLeadingLevel(String line) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^(?:\\d{4}-\\d{2}-\\d{2}[T ]\\S+\\s+)?\\[?(INFO|DEBUG|TRACE|NOTICE|WARN|WARNING|ERROR|ERR|FATAL|CRITICAL)\\]?(?:\\s|:|$)",
                        java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(line);
        return m.find() ? m.group(1).toUpperCase(Locale.ROOT) : null;
    }
}
