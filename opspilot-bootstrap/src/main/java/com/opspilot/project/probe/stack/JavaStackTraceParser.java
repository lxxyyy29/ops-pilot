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
 * Java / Spring Boot 深度异常栈解析器：
 * - 自动过滤 Maven 尾部废话（[ERROR] [Help 1]、For more information...、To see the full stack trace...）
 * - 沿着嵌套 Caused by: 链自动下钻到最深层 Root Cause
 * - 优先匹配项目 basePackage 的首帧业务代码（ClassName.java:line），无 basePackage 时自动跳过 JDK/Spring/Apache 框架帧
 */
@Component
@Order(10)
public class JavaStackTraceParser implements StackTraceParser {

    private static final Pattern EXCEPTION_HEADER = Pattern.compile(
            "(?:^|.*\\s)((?:[a-zA-Z0-9_]+\\.)+[A-Z][A-Za-z0-9_$]*(?:Exception|Error|Throwable))(?::\\s*(.*))?$"
    );
    private static final Pattern CAUSED_BY_HEADER = Pattern.compile(
            "^\\s*Caused by:\\s*([a-zA-Z0-9_.$]+)(?::\\s*(.*))?$"
    );
    private static final Pattern STACK_FRAME = Pattern.compile(
            "^\\s*at\\s+([a-zA-Z0-9_.$<>-]+)\\(([^:()]+):(\\d+)\\)"
    );
    private static final List<String> FRAMEWORK_PREFIXES = List.of(
            "java.", "javax.", "jakarta.", "jdk.", "sun.", "com.sun.",
            "org.springframework.", "org.apache.", "org.hibernate.", "org.mybatis.",
            "com.baomidou.", "io.netty.", "com.zaxxer.", "org.junit.", "org.mockito.",
            "org.redisson.", "reactor.", "io.projectreactor."
    );

    @Override
    public String language() {
        return "JAVA";
    }

    @Override
    public boolean supports(String content) {
        return content != null && (content.contains("Caused by:")
                || content.contains("\tat ")
                || content.contains("    at ")
                || content.contains("Exception:"));
    }

    @Override
    public List<RootExceptionEvidence> extract(
            String content,
            String sourceName,
            String sourceType,
            String basePackage,
            int maxBlocks) {
        String[] rawLines = content.split("\\R");
        List<List<String>> blocks = new ArrayList<>();
        List<String> current = null;

        for (String raw : rawLines) {
            String trimmed = raw.trim();
            if (isMavenNoise(trimmed)) {
                continue;
            }
            boolean isFrame = raw.startsWith("\tat ") || raw.startsWith("    at ") || trimmed.startsWith("at ")
                    || trimmed.startsWith("Caused by:") || trimmed.startsWith("Suppressed:")
                    || trimmed.matches("^\\.\\.\\.\\s*\\d+\\s+(more|common frames omitted).*");

            if (isFrame) {
                if (current != null && current.size() < 120) {
                    current.add(raw);
                }
                continue;
            }

            Matcher headerMatcher = EXCEPTION_HEADER.matcher(trimmed);
            if (headerMatcher.find()) {
                if (current != null && !current.isEmpty()) {
                    blocks.add(current);
                }
                current = new ArrayList<>();
                current.add(raw);
            } else if (current != null) {
                blocks.add(current);
                current = null;
            }
        }
        if (current != null && !current.isEmpty()) {
            blocks.add(current);
        }

        List<RootExceptionEvidence> results = new ArrayList<>();
        Set<String> dedup = new LinkedHashSet<>();

        // 倒序遍历，最新异常排前面
        Collections.reverse(blocks);
        for (List<String> block : blocks) {
            if (results.size() >= maxBlocks) {
                break;
            }
            RootExceptionEvidence parsed = parseBlock(block, sourceName, sourceType, basePackage);
            if (parsed == null) {
                continue;
            }
            String key = parsed.exceptionType() + "|" + parsed.sourceFile() + "|" + parsed.lineNumber() + "|" + parsed.rootMessage();
            if (dedup.add(key)) {
                results.add(parsed);
            }
        }
        return results;
    }

    private RootExceptionEvidence parseBlock(
            List<String> block,
            String sourceName,
            String sourceType,
            String basePackage) {
        String rootType = null;
        String rootMsg = "";

        // 沿嵌套 Caused by 链向下覆盖，最终保留最底层 Root Cause
        for (String line : block) {
            String trimmed = line.trim();
            Matcher caused = CAUSED_BY_HEADER.matcher(trimmed);
            if (caused.find()) {
                rootType = caused.group(1).trim();
                rootMsg = caused.group(2) != null ? caused.group(2).trim() : "";
                continue;
            }
            if (rootType == null) {
                Matcher header = EXCEPTION_HEADER.matcher(trimmed);
                if (header.find()) {
                    rootType = header.group(1).trim();
                    rootMsg = header.group(2) != null ? header.group(2).trim() : "";
                }
            }
        }
        if (rootType == null) {
            return null;
        }

        // 定位业务首帧：优先命中 basePackage；其次找首个非框架帧
        String bizClassOrFunc = null;
        String bizFile = null;
        Integer bizLine = null;
        String fallbackClassOrFunc = null;
        String fallbackFile = null;
        Integer fallbackLine = null;
        List<String> keyFrames = new ArrayList<>();

        String pkgPrefix = (basePackage != null && !basePackage.isBlank()) ? basePackage.trim() : null;

        for (String line : block) {
            Matcher fm = STACK_FRAME.matcher(line);
            if (!fm.find()) {
                continue;
            }
            String classAndMethod = fm.group(1);
            String fileName = fm.group(2);
            int lineNo = Integer.parseInt(fm.group(3));
            String compactFrame = classAndMethod + "(" + fileName + ":" + lineNo + ")";

            boolean matchesPkg = pkgPrefix != null && classAndMethod.startsWith(pkgPrefix);
            boolean isFramework = isFrameworkFrame(classAndMethod);

            if (matchesPkg && bizFile == null) {
                bizClassOrFunc = classAndMethod;
                bizFile = resolveRelativeJavaHint(classAndMethod, fileName);
                bizLine = lineNo;
            }
            if (!isFramework && fallbackFile == null) {
                fallbackClassOrFunc = classAndMethod;
                fallbackFile = resolveRelativeJavaHint(classAndMethod, fileName);
                fallbackLine = lineNo;
            }
            if ((matchesPkg || !isFramework) && keyFrames.size() < 5) {
                keyFrames.add(compactFrame);
            }
        }

        String chosenClass = bizClassOrFunc != null ? bizClassOrFunc : fallbackClassOrFunc;
        String chosenFile = bizFile != null ? bizFile : fallbackFile;
        Integer chosenLine = bizLine != null ? bizLine : fallbackLine;

        String excerpt = String.join("\n", block.stream().limit(12).toList());
        if (excerpt.length() > 900) {
            excerpt = excerpt.substring(0, 900) + "...";
        }

        return new RootExceptionEvidence(
                sourceName,
                sourceType,
                language(),
                rootType,
                rootMsg,
                chosenClass,
                chosenFile,
                chosenLine,
                List.copyOf(keyFrames),
                excerpt
        );
    }

    private static String resolveRelativeJavaHint(String classAndMethod, String fileName) {
        int lastDot = classAndMethod.lastIndexOf('.');
        if (lastDot <= 0) {
            return fileName;
        }
        String className = classAndMethod.substring(0, lastDot);
        int pkgDot = className.lastIndexOf('.');
        if (pkgDot <= 0) {
            return fileName;
        }
        String pkgPath = className.substring(0, pkgDot).replace('.', '/');
        return pkgPath + "/" + fileName;
    }

    private static boolean isFrameworkFrame(String classAndMethod) {
        if (classAndMethod.contains("$$SpringCGLIB$$") || classAndMethod.contains("$Proxy")) {
            return true;
        }
        for (String prefix : FRAMEWORK_PREFIXES) {
            if (classAndMethod.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isMavenNoise(String trimmed) {
        if (trimmed.isEmpty()) return true;
        return trimmed.equals("[ERROR]")
                || trimmed.startsWith("[ERROR] [Help ")
                || trimmed.startsWith("[ERROR] For more information about the errors")
                || trimmed.startsWith("[ERROR] Re-run Maven using the -X")
                || trimmed.startsWith("[ERROR] To see the full stack trace")
                || trimmed.startsWith("[ERROR] -> [Help ")
                || trimmed.startsWith("[INFO] ----")
                || trimmed.equals("[INFO] BUILD FAILURE");
    }
}
