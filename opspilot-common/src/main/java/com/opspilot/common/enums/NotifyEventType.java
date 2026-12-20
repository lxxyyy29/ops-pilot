package com.opspilot.common.enums;

/**
 * 通知渠道可订阅的生命周期事件类型
 */
public enum NotifyEventType {
    TICKET_CREATED("建单告警"),
    RCA_READY("结论卡出炉"),
    PENDING_APPROVAL("待人工审批"),
    EXECUTION_RESULT("处置与复查结果"),
    MANUAL_REQUIRED("需人工接管"),
    TEST("渠道连通测试");

    private final String label;

    NotifyEventType(String label) {
        this.label = label;
    }

    public String getLabel() {
        return label;
    }

    public static NotifyEventType fromCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return NotifyEventType.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
