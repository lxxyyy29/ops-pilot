package com.opspilot.agent.toolkit;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 确定性证据台账（EvidenceLedger）：
 * - 每次只读 Tool 成功返回后自动分配递增编号（EV-1, EV-2...）并线程安全记账
 * - 提供确定性正则校验方法，识别 RCA 报告中引用的 [EV-x] 编号是否真实存在，拦截无证据或伪造编号的幻觉结论
 */
public class EvidenceLedger {

    private static final Pattern EVIDENCE_REF_PATTERN = Pattern.compile("\\[(EV-\\d+)]");

    private final AtomicInteger seq = new AtomicInteger(0);
    private final List<EvidenceEntry> entries = Collections.synchronizedList(new ArrayList<>());

    public record EvidenceEntry(
            String evidenceId,
            String toolName,
            String argumentsJson,
            Object result,
            String collectedAt
    ) {
    }

    public EvidenceEntry record(String toolName, String argumentsJson, Object result) {
        String id = "EV-" + seq.incrementAndGet();
        EvidenceEntry entry = new EvidenceEntry(
                id,
                toolName,
                argumentsJson,
                result,
                Instant.now().toString()
        );
        entries.add(entry);
        return entry;
    }

    public List<EvidenceEntry> snapshot() {
        synchronized (entries) {
            return List.copyOf(entries);
        }
    }

    public Set<String> allIds() {
        synchronized (entries) {
            Set<String> ids = new LinkedHashSet<>(entries.size());
            for (EvidenceEntry entry : entries) {
                ids.add(entry.evidenceId());
            }
            return ids;
        }
    }

    public boolean containsId(String evidenceId) {
        if (evidenceId == null || evidenceId.isBlank()) {
            return false;
        }
        return allIds().contains(evidenceId);
    }

    /**
     * 提取文本中所有形如 [EV-1] 的引用编号
     */
    public static Set<String> extractReferencedIds(String text) {
        if (text == null || text.isBlank()) {
            return Set.of();
        }
        Set<String> refs = new LinkedHashSet<>();
        Matcher matcher = EVIDENCE_REF_PATTERN.matcher(text);
        while (matcher.find()) {
            refs.add(matcher.group(1));
        }
        return refs;
    }

    /**
     * 找出文本中伪造（不在台账中）的 [EV-x] 引用编号
     */
    public List<String> findInvalidReferences(String text) {
        Set<String> validIds = allIds();
        List<String> invalid = new ArrayList<>();
        for (String ref : extractReferencedIds(text)) {
            if (!validIds.contains(ref)) {
                invalid.add(ref);
            }
        }
        return invalid;
    }

    /**
     * 校验文本是否至少引用了 1 个存在于台账中的真实 [EV-x] 编号
     */
    public boolean hasAnyValidReference(String text) {
        Set<String> validIds = allIds();
        for (String ref : extractReferencedIds(text)) {
            if (validIds.contains(ref)) {
                return true;
            }
        }
        return false;
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    public int size() {
        return entries.size();
    }
}
