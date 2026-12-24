package com.opspilot.project.probe.stack;

import com.opspilot.common.spi.ProjectProbePort.RootExceptionEvidence;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Go panic / fatal error / runtime/debug.Stack() goroutine 异常栈解析器：
 * 过滤 runtime/、net/http/ 与标准库帧，保留全部业务帧并优先定位 panic 抛出处的首个业务 .go 文件与行号。
 */
@Component
@Order(40)
public class GoStackTraceParser implements StackTraceParser {

    private static final Pattern GO_PANIC = Pattern.compile("^\\s*(?:panic|fatal error):\\s*(.+)$");
    private static final Pattern GO_GOROUTINE = Pattern.compile("^\\s*goroutine\\s+\\d+\\s+\\[[^\\]]+\\]:\\s*$");
    private static final Pattern GO_FILE_LINE = Pattern.compile("^\\s*([^\\s]+\\.go):(\\d+)(?:\\s+\\+0x[0-9a-fA-F]+)?$");
    private static final Pattern JSON_MSG_FIELD = Pattern.compile("\"msg\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");

    @Override
    public String language() {
        return "GO";
    }

    @Override
    public boolean supports(String content) {
        return content != null && (content.contains("panic:") || content.contains("fatal error:") || content.contains("goroutine "));
    }

    @Override
    public List<RootExceptionEvidence> extract(
            String content,
            String sourceName,
            String sourceType,
            String basePackage,
            int maxBlocks) {
        String[] lines = content.split("\\R");
        List<String[]> blocks = new ArrayList<>();
        List<String> current = null;
        String currentMsg = null;

        for (int idx = 0; idx < lines.length; idx++) {
            String line = lines[idx];
            Matcher panicMatcher = GO_PANIC.matcher(line);
            if (panicMatcher.matches()) {
                if (current != null && !current.isEmpty()) {
                    blocks.add(packBlock(currentMsg, current));
                }
                current = new ArrayList<>();
                current.add(line);
                currentMsg = panicMatcher.group(1).trim();
                continue;
            }
            if (current == null && GO_GOROUTINE.matcher(line).matches()) {
                current = new ArrayList<>();
                current.add(line);
                currentMsg = inferPrecedingPanicMessage(lines, idx);
                continue;
            }
            if (current != null) {
                if (line.trim().isEmpty() && current.size() > 2) {
                    blocks.add(packBlock(currentMsg, current));
                    current = null;
                    currentMsg = null;
                } else if (current.size() < 80) {
                    current.add(line);
                }
            }
        }
        if (current != null && !current.isEmpty()) {
            blocks.add(packBlock(currentMsg, current));
        }

        Collections.reverse(blocks);
        List<RootExceptionEvidence> results = new ArrayList<>();
        Set<String> dedup = new LinkedHashSet<>();

        for (String[] packed : blocks) {
            if (results.size() >= maxBlocks) break;
            String rootMsg = packed[0];
            String[] blockLines = new String[packed.length - 1];
            System.arraycopy(packed, 1, blockLines, 0, blockLines.length);

            String bizFile = null;
            Integer bizLine = null;
            String bizFunc = null;
            String originFile = null;
            Integer originLine = null;
            String originFunc = null;
            boolean sawRuntimePanic = false;
            List<String> frames = new ArrayList<>();

            for (int i = 1; i < blockLines.length; i++) {
                Matcher fm = GO_FILE_LINE.matcher(blockLines[i]);
                if (!fm.matches()) continue;
                String file = fm.group(1).replace('\\', '/');
                int lineNo = Integer.parseInt(fm.group(2));
                String prev = blockLines[i - 1].trim();
                String func = (!prev.isEmpty()
                        && !prev.startsWith("goroutine ")
                        && !prev.startsWith("panic:")
                        && !prev.startsWith("fatal error:")
                        && !prev.startsWith("created by "))
                        ? prev
                        : null;
                if (isRuntimePanicFrame(file)) {
                    sawRuntimePanic = true;
                    continue;
                }
                if (isRuntimeOrStdlibFrame(file)) {
                    continue;
                }
                if (bizFile == null) {
                    bizFile = file;
                    bizLine = lineNo;
                    bizFunc = func;
                }
                // 若经过 runtime/panic.go（典型 HTTP recoverMiddleware 调用 debug.Stack()），
                // 优先将 panic() 之后的第一个业务帧作为真正根因抛点，同时保留 recover 帧在 keyFrames 中。
                if (sawRuntimePanic && originFile == null) {
                    originFile = file;
                    originLine = lineNo;
                    originFunc = func;
                }
                if (frames.size() < 6) {
                    frames.add((func != null ? func + " " : "") + file + ":" + lineNo);
                }
            }

            if (bizFile == null && frames.isEmpty()) {
                continue;
            }

            String targetFile = originFile != null ? originFile : bizFile;
            Integer targetLine = originLine != null ? originLine : bizLine;
            String targetFunc = originFunc != null ? originFunc : bizFunc;
            String normalizedMsg = (rootMsg == null || rootMsg.isBlank()) ? "Go goroutine stack trace" : rootMsg;
            String key = "GoPanic|" + targetFile + "|" + targetLine + "|" + normalizedMsg;
            if (dedup.add(key)) {
                int excerptLen = Math.min(blockLines.length, 16);
                StringBuilder ex = new StringBuilder();
                for (int i = 0; i < excerptLen; i++) {
                    if (i > 0) ex.append('\n');
                    ex.append(blockLines[i]);
                }
                results.add(new RootExceptionEvidence(
                        sourceName, sourceType, language(), "GoPanic", normalizedMsg,
                        targetFunc, targetFile, targetLine, List.copyOf(frames), ex.toString()
                ));
            }
        }
        return results;
    }

    private static String[] packBlock(String msg, List<String> lines) {
        String[] packed = new String[lines.size() + 1];
        packed[0] = msg == null ? "" : msg;
        for (int i = 0; i < lines.size(); i++) {
            packed[i + 1] = lines.get(i);
        }
        return packed;
    }

    private static String inferPrecedingPanicMessage(String[] lines, int goroutineIdx) {
        int start = Math.max(0, goroutineIdx - 3);
        for (int i = goroutineIdx - 1; i >= start; i--) {
            String raw = lines[i].trim();
            if (raw.isEmpty() || raw.equalsIgnoreCase("goroutine stack trace:")) {
                continue;
            }
            Matcher jm = JSON_MSG_FIELD.matcher(raw);
            if (jm.find()) {
                String msg = jm.group(1).replace("\\\"", "\"").replace("\\\\", "\\").trim();
                if (!msg.isEmpty()) {
                    return msg;
                }
            }
            String lower = raw.toLowerCase(java.util.Locale.ROOT);
            if (lower.contains("panic") || lower.contains("fatal") || lower.contains("error")) {
                return raw.length() > 240 ? raw.substring(0, 240) : raw;
            }
        }
        return lines[goroutineIdx].trim().replaceAll(":$", "");
    }

    private static boolean isRuntimePanicFrame(String file) {
        return file.equals("runtime/panic.go")
                || file.endsWith("/runtime/panic.go");
    }

    private static boolean isRuntimeOrStdlibFrame(String file) {
        return file.startsWith("runtime/")
                || file.contains("/runtime/")
                || file.contains("/usr/local/go/src/")
                || file.startsWith("net/http/");
    }
}
