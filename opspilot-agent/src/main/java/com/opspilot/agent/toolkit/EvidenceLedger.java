package com.opspilot.agent.toolkit;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 确定性证据台账（EvidenceLedger）：
 * 每次只读 Tool 成功返回后自动分配递增编号（EV-1, EV-2...）并记账，
 * 供最终 RCA 报告引用与落盘 ops_ticket.evidence_snapshot，杜绝无证据编造结论。
 */
public class EvidenceLedger {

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

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    public int size() {
        return entries.size();
    }
}
