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
 * Node.js / TypeScript (V8) 异常栈解析器：
 * 过滤 node_modules 与 node:internal 帧，定位首帧业务 .ts / .js 文件与行号。
 */
@Component
@Order(30)
public class NodeStackTraceParser implements StackTraceParser {

    private static final Pattern NODE_ERROR_HEADER = Pattern.compile(
            "^\\s*([A-Z][A-Za-z0-9_]*Error)(?::\\s*(.*))?$"
    );
    private static final Pattern NODE_FRAME_WITH_FN = Pattern.compile(
            "^\\s*at\\s+([^(\\s]+(?:\\s+[^(\\s]+)?)\\s+\\(([^()]+):(\\d+):\\d+\\)$"
    );
    private static final Pattern NODE_FRAME_ANON = Pattern.compile(
            "^\\s*at\\s+([^(\\s]+):(\\d+):\\d+$"
    );

    @Override
    public String language() {
        return "NODE";
    }

    @Override
    public boolean supports(String content) {
        return content != null && (content.contains(".js:") || content.contains(".ts:") || content.contains(".mjs:"));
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
            String trimmed = line.trim();
            boolean isNodeFrame = NODE_FRAME_WITH_FN.matcher(line).matches() || NODE_FRAME_ANON.matcher(line).matches();
            if (isNodeFrame) {
                if (current != null && current.size() < 80) {
                    current.add(line);
                }
                continue;
            }
            if (NODE_ERROR_HEADER.matcher(trimmed).matches()) {
                if (current != null && current.size() > 1) {
                    blocks.add(current);
                }
                current = new ArrayList<>();
                current.add(line);
            } else if (current != null) {
                if (current.size() > 1) {
                    blocks.add(current);
                }
                current = null;
            }
        }
        if (current != null && current.size() > 1) {
            blocks.add(current);
        }

        Collections.reverse(blocks);
        List<RootExceptionEvidence> results = new ArrayList<>();
        Set<String> dedup = new LinkedHashSet<>();

        for (List<String> block : blocks) {
            if (results.size() >= maxBlocks) break;
            Matcher hm = NODE_ERROR_HEADER.matcher(block.get(0).trim());
            if (!hm.find()) continue;
            String errType = hm.group(1);
            String errMsg = hm.group(2) != null ? hm.group(2).trim() : "";

            String bizFile = null;
            Integer bizLine = null;
            String bizFn = null;
            List<String> frames = new ArrayList<>();

            for (int i = 1; i < block.size(); i++) {
                String line = block.get(i);
                String fn = "<anonymous>";
                String file = null;
                Integer lineNo = null;

                Matcher m1 = NODE_FRAME_WITH_FN.matcher(line);
                if (m1.matches()) {
                    fn = m1.group(1).trim();
                    file = m1.group(2).replace('\\', '/');
                    lineNo = Integer.parseInt(m1.group(3));
                } else {
                    Matcher m2 = NODE_FRAME_ANON.matcher(line);
                    if (m2.matches()) {
                        file = m2.group(1).replace('\\', '/');
                        lineNo = Integer.parseInt(m2.group(2));
                    }
                }
                if (file == null) continue;
                boolean thirdParty = file.contains("node_modules") || file.startsWith("node:") || file.startsWith("internal/");
                if (!thirdParty && bizFile == null) {
                    bizFile = file;
                    bizLine = lineNo;
                    bizFn = fn;
                }
                if (!thirdParty && frames.size() < 5) {
                    frames.add(fn + " (" + file + ":" + lineNo + ")");
                }
            }

            if (bizFile == null) continue;
            String key = errType + "|" + bizFile + "|" + bizLine + "|" + errMsg;
            if (dedup.add(key)) {
                String excerpt = String.join("\n", block.stream().limit(10).toList());
                results.add(new RootExceptionEvidence(
                        sourceName, sourceType, language(), errType, errMsg,
                        bizFn, bizFile, bizLine, List.copyOf(frames), excerpt
                ));
            }
        }
        return results;
    }
}
