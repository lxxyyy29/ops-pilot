package com.opspilot.rag.ingest;

import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Markdown SOP 标题层级递归切块器（单块 400~500 字，重叠 60 字，保留完整 headingPath 上下文）
 */
@Component
public class SopMarkdownSplitter {

    private static final Pattern HEADING_PATTERN = Pattern.compile("^(#{1,4})\\s+(.+)$");
    private static final int DEFAULT_MAX_CHUNK_CHARS = 480;
    private static final int DEFAULT_OVERLAP_CHARS = 60;

    public record MarkdownChunk(int chunkIndex, String headingPath, String content) {
    }

    public List<MarkdownChunk> split(String docTitle, String markdown) {
        return split(docTitle, markdown, DEFAULT_MAX_CHUNK_CHARS, DEFAULT_OVERLAP_CHARS);
    }

    public List<MarkdownChunk> split(String docTitle, String markdown, int maxChars, int overlapChars) {
        if (markdown == null || markdown.isBlank()) {
            return List.of();
        }
        int safeMax = Math.max(120, maxChars);
        int safeOverlap = Math.max(0, Math.min(overlapChars, safeMax / 3));

        List<Section> sections = parseSections(docTitle, markdown);
        List<MarkdownChunk> result = new ArrayList<>();
        int index = 0;

        for (Section section : sections) {
            String body = section.body().trim();
            if (body.isEmpty()) {
                continue;
            }
            if (body.length() <= safeMax) {
                result.add(new MarkdownChunk(index++, section.headingPath(), body));
                continue;
            }

            // 过长章节按滑动重叠窗口切块，尽量落在换行/句号边界
            int start = 0;
            while (start < body.length()) {
                int end = Math.min(body.length(), start + safeMax);
                if (end < body.length()) {
                    int breakPos = findNaturalBreak(body, start + safeMax / 2, end);
                    if (breakPos > start) {
                        end = breakPos;
                    }
                }
                String piece = body.substring(start, end).trim();
                if (!piece.isEmpty()) {
                    result.add(new MarkdownChunk(index++, section.headingPath(), piece));
                }
                if (end >= body.length()) {
                    break;
                }
                start = Math.max(start + 1, end - safeOverlap);
            }
        }
        return result;
    }

    private record Section(String headingPath, String body) {
    }

    private record HeadingNode(int level, String title) {
    }

    private List<Section> parseSections(String docTitle, String markdown) {
        String[] lines = markdown.replace("\r\n", "\n").split("\n");
        Deque<HeadingNode> stack = new ArrayDeque<>();
        List<Section> sections = new ArrayList<>();
        StringBuilder currentBody = new StringBuilder();
        String currentPath = docTitle != null && !docTitle.isBlank() ? docTitle : "ROOT";

        for (String line : lines) {
            Matcher matcher = HEADING_PATTERN.matcher(line.trim());
            if (matcher.matches()) {
                if (!currentBody.isEmpty()) {
                    sections.add(new Section(currentPath, currentBody.toString()));
                    currentBody.setLength(0);
                }
                int level = matcher.group(1).length();
                String title = matcher.group(2).trim();
                while (!stack.isEmpty() && stack.peek().level() >= level) {
                    stack.pop();
                }
                stack.push(new HeadingNode(level, title));
                currentPath = formatHeadingPath(docTitle, stack);
            } else {
                currentBody.append(line).append('\n');
            }
        }

        if (!currentBody.isEmpty()) {
            sections.add(new Section(currentPath, currentBody.toString()));
        }
        return sections;
    }

    private String formatHeadingPath(String docTitle, Deque<HeadingNode> stack) {
        List<String> parts = new ArrayList<>();
        if (docTitle != null && !docTitle.isBlank()) {
            parts.add(docTitle);
        }
        List<HeadingNode> ordered = new ArrayList<>(stack);
        for (int i = ordered.size() - 1; i >= 0; i--) {
            String title = ordered.get(i).title();
            if (parts.isEmpty() || !parts.get(parts.size() - 1).equals(title)) {
                parts.add(title);
            }
        }
        return String.join(" > ", parts);
    }

    private int findNaturalBreak(String text, int minPos, int maxPos) {
        for (int i = maxPos - 1; i >= minPos; i--) {
            char c = text.charAt(i);
            if (c == '\n' || c == '。' || c == '；' || c == ';' || c == '.') {
                return i + 1;
            }
        }
        return maxPos;
    }
}
