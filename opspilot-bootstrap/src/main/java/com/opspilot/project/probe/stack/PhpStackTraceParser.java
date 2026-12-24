package com.opspilot.project.probe.stack;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.spi.ProjectProbePort.RootExceptionEvidence;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PHP 异常栈与结构化错误日志解析器：
 * 1. PHP Fatal error / Uncaught Exception 多行堆栈（in /path/file.php on line 42 与 #0 /path/file.php(30): func()）
 * 2. PHP NDJSON/JSON 错误日志中的 file/line 字段及正文内 "at /path/file.php:31"（兼容 json_encode 的 \/ 转义）
 * 跳过 vendor/ 与 phpunit 依赖帧，优先定位业务 .php 文件与行号。
 */
@Component
@Order(50)
public class PhpStackTraceParser implements StackTraceParser {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern PHP_FATAL_LINE = Pattern.compile(
            "PHP\\s+(?:Fatal error|Parse error|Warning|Notice|Deprecated|Uncaught\\s+[A-Za-z0-9_\\\\]+):\\s*(.+?)\\s+in\\s+(.+?\\.php)\\s+on\\s+line\\s+(\\d+)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern PHP_STACK_FRAME = Pattern.compile(
            "^\\s*#\\d+\\s+(.+?\\.php)\\((\\d+)\\):\\s*(.+)$"
    );
    private static final Pattern PHP_INLINE_FILE_LINE = Pattern.compile(
            "([A-Za-z0-9_./\\\\-]+\\.php):(\\d+)"
    );
    private static final Pattern ERROR_LEVEL = Pattern.compile(
            "(?i)^(error|err|fatal|critical|alert|emergency)$"
    );
    private static final Pattern INLINE_CLASS_EXC = Pattern.compile(
            "\\b([A-Za-z0-9_\\\\]+(?:Exception|Error))\\b"
    );

    @Override
    public String language() {
        return "PHP";
    }

    @Override
    public boolean supports(String content) {
        if (content == null || content.isBlank()) {
            return false;
        }
        String unescaped = content.replace("\\/", "/");
        return unescaped.contains(".php");
    }

    @Override
    public List<RootExceptionEvidence> extract(
            String content,
            String sourceName,
            String sourceType,
            String basePackage,
            int maxBlocks) {
        if (content == null || content.isBlank() || maxBlocks <= 0) {
            return List.of();
        }
        String[] lines = content.split("\\R");
        List<RootExceptionEvidence> results = new ArrayList<>();
        Set<String> dedup = new LinkedHashSet<>();

        // 1. 优先解析 PHP 原生 Fatal / Uncaught 多行堆栈（倒序保留最新）
        for (int i = lines.length - 1; i >= 0 && results.size() < maxBlocks; i--) {
            String raw = lines[i];
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String line = raw.replace("\\/", "/").trim();
            Matcher fm = PHP_FATAL_LINE.matcher(line);
            if (fm.find()) {
                String msg = fm.group(1).trim();
                String file = fm.group(2).replace('\\', '/').trim();
                int lineNo = Integer.parseInt(fm.group(3));
                String exType = extractExceptionType(line, "PhpFatalError");

                List<String> frames = new ArrayList<>();
                String bizFile = isThirdPartyPhp(file) ? null : file;
                Integer bizLine = bizFile != null ? lineNo : null;
                String bizFunc = null;
                for (int j = i + 1; j < lines.length && frames.size() < 12; j++) {
                    String fLine = lines[j].replace("\\/", "/").trim();
                    if (fLine.equals("Stack trace:")) {
                        continue;
                    }
                    Matcher sm = PHP_STACK_FRAME.matcher(fLine);
                    if (!sm.matches()) {
                        if (!frames.isEmpty() || !fLine.startsWith("#")) {
                            break;
                        }
                        continue;
                    }
                    String ff = sm.group(1).replace('\\', '/').trim();
                    int fl = Integer.parseInt(sm.group(2));
                    String fn = sm.group(3).trim();
                    if (!isThirdPartyPhp(ff) && bizFile == null) {
                        bizFile = ff;
                        bizLine = fl;
                        bizFunc = fn;
                    }
                    frames.add(ff + ":" + fl + " " + fn);
                }
                String resolvedFile = bizFile != null ? bizFile : file;
                int resolvedLine = bizLine != null ? bizLine : lineNo;
                String key = exType + "|" + resolvedFile + "|" + resolvedLine + "|" + normalizeDedupText(msg);
                if (dedup.add(key)) {
                    results.add(new RootExceptionEvidence(
                            sourceName, sourceType, "PHP", exType,
                            truncate(msg, 240), bizFunc, resolvedFile, resolvedLine,
                            frames, truncate(line, 300)
                    ));
                }
                continue;
            }

            // 2. 解析 PHP 结构化 JSON/NDJSON 错误日志（提取 file/line 或正文内 file.php:line）
            if (line.startsWith("{")) {
                RootExceptionEvidence jsonEv = tryParsePhpJsonLine(raw, sourceName, sourceType);
                if (jsonEv != null) {
                    String key = jsonEv.exceptionType() + "|" + jsonEv.sourceFile() + "|" + jsonEv.lineNumber()
                            + "|" + normalizeDedupText(jsonEv.rootMessage());
                    if (dedup.add(key)) {
                        results.add(jsonEv);
                    }
                }
            }
        }
        return results;
    }

    private RootExceptionEvidence tryParsePhpJsonLine(String rawLine, String sourceName, String sourceType) {
        try {
            JsonNode n = MAPPER.readTree(rawLine.trim());
            if (!n.isObject()) {
                return null;
            }
            String level = firstText(n, "level", "severity", "severityText");
            String msg = firstText(n, "msg", "message", "event", "error");
            String file = firstText(n, "file", "sourceFile");
            Integer lineNo = parseIntNode(n.get("line"));
            if (lineNo == null) {
                lineNo = parseIntNode(n.get("lineNumber"));
            }

            boolean isErr = (level != null && ERROR_LEVEL.matcher(level.trim()).matches())
                    || (msg != null && msg.toLowerCase(Locale.ROOT).contains("fatal"));
            if (!isErr) {
                return null;
            }

            String unescapedMsg = msg != null ? msg.replace("\\/", "/") : rawLine.replace("\\/", "/");
            String resolvedFile = file != null ? file.replace("\\/", "/").replace('\\', '/').trim() : null;
            Integer resolvedLine = lineNo;

            // 正文内的业务文件:行号（例如 handlers.php 调 db.php:30 抛出异常时，正文指向真正源头 db.php:30）
            Matcher inline = PHP_INLINE_FILE_LINE.matcher(unescapedMsg);
            String inlineFile = null;
            Integer inlineLine = null;
            while (inline.find()) {
                String candidate = inline.group(1).replace('\\', '/').trim();
                if (!isThirdPartyPhp(candidate)) {
                    inlineFile = candidate;
                    inlineLine = Integer.parseInt(inline.group(2));
                    break;
                }
            }
            if (inlineFile != null) {
                resolvedFile = inlineFile;
                resolvedLine = inlineLine;
            }
            if (resolvedFile == null || !resolvedFile.toLowerCase(Locale.ROOT).endsWith(".php")) {
                return null;
            }

            List<String> frames = new ArrayList<>();
            if (inlineFile != null) {
                frames.add(inlineFile + ":" + inlineLine);
            }
            if (file != null) {
                String caller = file.replace("\\/", "/").replace('\\', '/').trim()
                        + (lineNo != null ? ":" + lineNo : "");
                if (!frames.contains(caller)) {
                    frames.add(caller);
                }
            }

            String exType = extractExceptionType(unescapedMsg, "PhpLogError");
            return new RootExceptionEvidence(
                    sourceName, sourceType, "PHP", exType,
                    truncate(unescapedMsg, 240), null, resolvedFile, resolvedLine,
                    frames, truncate(unescapedMsg, 300)
            );
        } catch (Exception ignored) {
            return null;
        }
    }

    private static boolean isThirdPartyPhp(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.contains("/vendor/") || lower.contains("phar://");
    }

    private static String extractExceptionType(String text, String fallback) {
        Matcher m = INLINE_CLASS_EXC.matcher(text);
        if (m.find()) {
            return m.group(1);
        }
        if (text.contains("Fatal error")) {
            return "PhpFatalError";
        }
        if (text.contains("Parse error")) {
            return "PhpParseError";
        }
        return fallback;
    }

    private static String normalizeDedupText(String s) {
        if (s == null) {
            return "";
        }
        return s.replaceAll("\"ts\"\\s*:\\s*\\d+", "\"ts\":0")
                .replaceFirst("^\\d{4}-\\d{2}-\\d{2}T\\S+\\s+", "")
                .trim();
    }

    private static String firstText(JsonNode n, String... keys) {
        for (String k : keys) {
            JsonNode v = n.get(k);
            if (v != null && !v.isNull() && !v.asText().isBlank()) {
                return v.asText();
            }
        }
        return null;
    }

    private static Integer parseIntNode(JsonNode n) {
        if (n == null || n.isNull()) {
            return null;
        }
        if (n.isInt() || n.isLong()) {
            return n.asInt();
        }
        try {
            return Integer.parseInt(n.asText().trim());
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String truncate(String s, int maxLen) {
        if (s == null || s.length() <= maxLen) {
            return s == null ? "" : s;
        }
        return s.substring(0, maxLen) + "...";
    }
}
