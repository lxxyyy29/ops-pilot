package com.opspilot.common.enums;

/**
 * 告警与工单优先级（priorityRank 越小优先级越高，供分级限流与老化排序使用）
 */
public enum Severity {
    P0(0),
    P1(1),
    P2(2);

    private final int priorityRank;

    Severity(int priorityRank) {
        this.priorityRank = priorityRank;
    }

    public int getPriorityRank() {
        return priorityRank;
    }
}
