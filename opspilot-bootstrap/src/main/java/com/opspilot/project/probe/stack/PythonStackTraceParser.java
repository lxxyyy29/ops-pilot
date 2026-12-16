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
 * Python 异常栈解析器（覆盖 LightRAG / FastAPI / Flask / PyTorch 等服务）：
 * 解析 Traceback (most recent call last) 块，过滤 site-packages 与系统库，取最末业务帧 文件:行号 与底行异常。
 */
@Component
@Order(20)
public class PythonStackTraceParser implements StackTraceParser {

    private static final Pattern PY_FRAME = Pattern.compile(
            "^\\s*File\\s+\"([^\"]+)\",\\s*line\\s+(\\d+),\\s*in\\s+(.+)$"
    );
    private static final Pattern PY_ERROR_LINE = Pattern.compile(
            "^([A-Za-z_][A-Za-z0-9_.]*(?:Error|Exception|Exit|Interrupt|Warning))(?::\\s*(.*))?$"
    );

    @Override
    public String language() {
        return "PYTHON";
    }

    @Override
    public boolean supports(String content) {
        return content != null && content.contains("Traceback (most recent call last):");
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
            if (line.contains("Traceback (most recent call last):")) {
                if (current != null && !current.isEmpty()) {
                    blocks.add(current);
                }
                current = new ArrayList<>();
                current.add(line);
                continue;
            }
            if (current != null) {
                current.add(line);
                if (PY_ERROR_LINE.matcher(line.trim()).matches() && !line.startsWith(" ")) {
                    blocks.add(current);
                    current = null;
                } else if (current.size() > 80) {
                    blocks.add(current);
                    current = null;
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
            String errType = "PythonException";
            String errMsg = "";
            String appFile = null;
            Integer appLine = null;
            String appFunc = null;
            String lastFile = null;
            Integer lastLine = null;
            String lastFunc = null;
            List<String> frames = new ArrayList<>();

            for (String line : block) {
                Matcher fm = PY_FRAME.matcher(line);
                if (fm.find()) {
                    String file = fm.group(1).replace('\\', '/');
                    int lineNo = Integer.parseInt(fm.group(2));
                    String func = fm.group(3).trim();
                    lastFile = file;
                    lastLine = lineNo;
                    lastFunc = func;
                    boolean thirdParty = file.contains("site-packages") || file.contains("/usr/lib/python")
                            || file.contains("\\Lib\\");
                    if (!thirdParty) {
                        appFile = file;
                        appLine = lineNo;
                        appFunc = func;
                    }
                    frames.add(file + ":" + lineNo + " in " + func);
                } else {
                    Matcher em = PY_ERROR_LINE.matcher(line.trim());
                    if (em.matches()) {
                        errType = em.group(1);
                        errMsg = em.group(2) != null ? em.group(2).trim() : "";
                    }
                }
            }

            String chosenFile = appFile != null ? appFile : lastFile;
            Integer chosenLine = appLine != null ? appLine : lastLine;
            String chosenFunc = appFunc != null ? appFunc : lastFunc;
            if (chosenFile == null && "PythonException".equals(errType)) {
                continue;
            }
            String key = errType + "|" + chosenFile + "|" + chosenLine + "|" + errMsg;
            if (dedup.add(key)) {
                List<String> tailFrames = frames.size() > 5 ? frames.subList(frames.size() - 5, frames.size()) : frames;
                String excerpt = String.join("\n", block.stream().limit(14).toList());
                results.add(new RootExceptionEvidence(
                        sourceName, sourceType, language(), errType, errMsg,
                        chosenFunc, chosenFile, chosenLine, List.copyOf(tailFrames), excerpt
                ));
            }
        }
        return results;
    }
}
