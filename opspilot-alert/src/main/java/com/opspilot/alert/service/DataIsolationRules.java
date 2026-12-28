package com.opspilot.alert.service;

import com.opspilot.alert.entity.OpsTicket;

import java.util.Locale;

/**
 * 直连真实数据与演示种子数据的统一隔离规则（纯逻辑，无 IO）。
 * 约定：
 * - 演示种子工单：ticket_no 以 OPS-DEMO- 开头，或 alert_fingerprint 以 demo-fp- 开头；
 * - 演示种子信号：fingerprint 以 demo-sig- / demo-fp- 开头，或关联到 OPS-DEMO-% 工单；
 * - 已接入真实项目工单：非演示工单，且 target_project_id 非空并指向 ops_target_project 中仍存在的项目。
 */
public final class DataIsolationRules {

    public static final String DEMO_TICKET_PREFIX = "OPS-DEMO-";
    public static final String DEMO_FINGERPRINT_PREFIX = "demo-fp-";
    public static final String DEMO_SIGNAL_FP_PREFIX = "demo-sig-";

    public enum TicketDataScope {
        /** 仅返回仍存在于 ops_target_project 的真实接入项目工单（默认直连工作台口径，不含演示与测试孤儿单） */
        PROJECTS,
        /** 返回非演示且未指向已删除项目的工单（兼容无 projectKey 的真实外部告警/本地验证） */
        REAL,
        /** 仅返回演示种子工单 */
        DEMO,
        /** 不过滤（仅显式排障/管理场景） */
        ALL;

        public static TicketDataScope parseOrDefault(String raw, TicketDataScope fallback) {
            if (raw == null || raw.isBlank()) {
                return fallback;
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "projects", "project", "connected" -> PROJECTS;
                case "real", "live" -> REAL;
                case "demo" -> DEMO;
                case "all" -> ALL;
                default -> fallback;
            };
        }
    }

    private DataIsolationRules() {
    }

    public static boolean isDemoTicket(OpsTicket ticket) {
        if (ticket == null) {
            return false;
        }
        return isDemoTicketFields(ticket.getTicketNo(), ticket.getAlertFingerprint());
    }

    public static boolean isDemoTicketFields(String ticketNo, String alertFingerprint) {
        if (ticketNo != null && ticketNo.trim().toUpperCase(Locale.ROOT).startsWith(DEMO_TICKET_PREFIX)) {
            return true;
        }
        return alertFingerprint != null
                && alertFingerprint.trim().toLowerCase(Locale.ROOT).startsWith(DEMO_FINGERPRINT_PREFIX);
    }

    public static boolean isDemoSignalFields(String fingerprint, String linkedTicketNo) {
        if (fingerprint != null) {
            String lower = fingerprint.trim().toLowerCase(Locale.ROOT);
            if (lower.startsWith(DEMO_SIGNAL_FP_PREFIX) || lower.startsWith(DEMO_FINGERPRINT_PREFIX)) {
                return true;
            }
        }
        return linkedTicketNo != null
                && linkedTicketNo.trim().toUpperCase(Locale.ROOT).startsWith(DEMO_TICKET_PREFIX);
    }
}
