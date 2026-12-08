package com.opspilot.common.enums;

/**
 * 告警严重级别（同时决定 Redis+Lua 限流分级水位与排队权重）
 */
public enum Severity {
    P0(1, 1.00),
    P1(2, 0.70),
    P2(3, 0.40);

    private final int priorityRank;
    private final double capacityRatio;

    Severity(int priorityRank, double capacityRatio) {
        this.priorityRank = priorityRank;
        this.capacityRatio = capacityRatio;
    }

    public int getPriorityRank() {
        return priorityRank;
    }

    public double getCapacityRatio() {
        return capacityRatio;
    }
}
