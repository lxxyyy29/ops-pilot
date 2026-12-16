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
 * Go panic / goroutine 异常栈解析器：
 * 过滤 runtime/ 与标准库帧，定位首个业务 .go 文件与行号。
 */
@Component
@Order(40)
public class GoStackTraceParser implements StackTraceParser {

    private static final Pattern GO_PANIC = Pattern.compile("^\\s*(?:panic|fatal error):\\s*(.+)$");
    private static final Pattern GO_FILE_LINE = Pattern.compile("^\\s*([^\\s]+\\.go):(\\d+)(?:\\s+\\+0x[0-9a-fA-F]+)?$");

    @Override
    public String language() {
        return "GO";
    }

    @Override
    public boolean supports(String content) {
        return content != null && (content.contains("panic:") || content.contains("goroutine "));
    }

    @Override
    public List<RootExceptionEvidence> extract(
            String content,
            String sourceName,
            String sourceType,
            String basePackage,
            int maxBlocks) {
        String[] lines = content.split("\\R");
        List<List<String>> blocks = new ArrayList<>();
        List<String> current = null;

        for (String line : lines) {
            if (GO_PANIC.matcher(line).matches()) {
                if (current != null && !current.isEmpty()) {
                    blocks.add(current);
                }
                current = new ArrayList<>();
                current.add(line);
                continue;
            }
            if (current != null) {
                if (line.trim().isEmpty() && current.size() > 3) {
                    blocks.add(current);
                    current = null;
                } else if (current.size() < 80) {
                    current.add(line);
                }
            }
        }
        if (current != null && !current.isEmpty()) {
            blocks.add(current);
        }

        Collections.reverse(blocks);
        List<RootExceptionEvidence> results = new ArrayList<>();
        Set<String> dedup = new LinkedHashSet<>();

        for (List<String> block : blocks) {
            if (results.size() >= maxBlocks) break;
            Matcher pm = GO_PANIC.matcher(block.get(0));
            if (!pm.matches()) continue;
            String rootMsg = pm.group(1).trim();

            String bizFile = null;
            Integer bizLine = null;
            String bizFunc = null;
            List<String> frames = new ArrayList<>();

            for (int i = 1; i < block.size(); i++) {
                Matcher fm = GO_FILE_LINE.matcher(block.get(i));
                if (!fm.matches()) continue;
                String file = fm.group(1).replace('\\', '/');
                int lineNo = Integer.parseInt(fm.group(2));
                String func = (i > 1 && !block.get(i - 1).trim().startsWith("goroutine"))
                        ? block.get(i - 1).trim()
                        : null;
                boolean isRuntime = file.startsWith("runtime/")
                        || file.contains("/runtime/")
                        || file.contains("/usr/local/go/src/");
                if (!isRuntime && bizFile == null) {
                    bizFile = file;
                    bizLine = lineNo;
                    bizFunc = func;
                }
                if (!isRuntime && frames.size() < 5) {
                    frames.add((func != null ? func + " " : "") + file + ":" + lineNo);
                }
            }

            String key = "GoPanic|" + bizFile + "|" + bizLine + "|" + rootMsg;
            if (dedup.add(key)) {
                String excerpt = String.join("\n", block.stream().limit(12).toList());
                results.add(new RootExceptionEvidence(
                        sourceName, sourceType, language(), "GoPanic", rootMsg,
                        bizFunc, bizFile, bizLine, List.copyOf(frames), excerpt
                ));
            }
        }
        return results;
    }
}
