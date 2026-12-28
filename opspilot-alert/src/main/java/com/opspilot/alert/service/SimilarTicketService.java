package com.opspilot.alert.service;

import com.opspilot.alert.cache.TicketQueryCacheService;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.mapper.OpsTicketMapper;
import com.opspilot.common.enums.TicketStatus;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * 相似历史工单确定性检索服务（纯规则打分，不调用 LLM，不自动套用结论）。
 * 输出严格剔除 alertPayload / evidenceSnapshot / alertFingerprint 等原始敏感字段。
 */
@Service
public class SimilarTicketService {

    public static final int DEFAULT_LIMIT = 5;
    public static final int MIN_LIMIT = 1;
    public static final int MAX_LIMIT = 10;
    public static final int MAX_SUMMARY_LENGTH = 200;
    static final int CANDIDATE_SCAN_LIMIT = 200;

    static final int WEIGHT_FINGERPRINT = 50;
    static final int WEIGHT_SERVICE = 20;
    static final int WEIGHT_PROJECT = 15;
    static final int WEIGHT_FAULT_DOMAIN = 10;
    static final int WEIGHT_SEVERITY = 5;

    static final List<String> TERMINAL_STATUS_NAMES = Arrays.stream(TicketStatus.values())
            .filter(TicketStatus::isTerminal)
            .map(Enum::name)
            .toList();

    private final OpsTicketMapper opsTicketMapper;
    private final TicketQueryCacheService ticketQueryCacheService;

    @Autowired
    public SimilarTicketService(
            OpsTicketMapper opsTicketMapper,
            @Autowired(required = false) TicketQueryCacheService ticketQueryCacheService) {
        this.opsTicketMapper = opsTicketMapper;
        this.ticketQueryCacheService = ticketQueryCacheService;
    }

    /**
     * 对外安全视图：仅含白名单字段，不含 alertPayload / evidenceSnapshot / fingerprint 原文。
     */
    public record SimilarTicketView(
            String ticketNo,
            String serviceName,
            String faultDomain,
            String severity,
            String status,
            int score,
            List<String> matchReasons,
            String rcaSummary,
            LocalDateTime createTime,
            LocalDateTime updateTime
    ) {
    }

    public List<SimilarTicketView> findSimilar(String ticketNo, int limit) {
        OpsTicket target = loadTarget(ticketNo);
        int safeLimit = clampLimit(limit);

        String fp = normalize(target.getAlertFingerprint());
        String service = normalize(target.getServiceName());
        Long projectId = target.getTargetProjectId();
        String domain = normalize(target.getFaultDomain());
        String severity = normalize(target.getSeverity());

        if (fp == null && service == null && projectId == null && domain == null && severity == null) {
            return List.of();
        }

        boolean includeDemo = DataIsolationRules.isDemoTicket(target);
        List<OpsTicket> candidates = opsTicketMapper.selectSimilarCandidates(
                target.getTicketNo(),
                TERMINAL_STATUS_NAMES,
                fp,
                service,
                projectId,
                domain,
                severity,
                CANDIDATE_SCAN_LIMIT,
                includeDemo
        );
        return rankSimilarTickets(target, candidates, safeLimit);
    }

    /**
     * 纯函数：按确定性规则过滤、打分、排序并投影相似历史工单。
     */
    public static List<SimilarTicketView> rankSimilarTickets(
            OpsTicket target,
            List<OpsTicket> candidates,
            int limit) {
        if (target == null || candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        int safeLimit = clampLimit(limit);
        String targetNo = normalize(target.getTicketNo());
        String targetFp = normalize(target.getAlertFingerprint());
        String targetService = normalize(target.getServiceName());
        Long targetProjectId = target.getTargetProjectId();
        String targetDomain = normalize(target.getFaultDomain());
        String targetSeverity = normalize(target.getSeverity());

        boolean targetIsDemo = DataIsolationRules.isDemoTicket(target);
        List<SimilarTicketView> matched = new ArrayList<>();
        for (OpsTicket candidate : candidates) {
            if (candidate == null) {
                continue;
            }
            if (!targetIsDemo && DataIsolationRules.isDemoTicket(candidate)) {
                continue;
            }
            if (isSelf(target.getId(), targetNo, candidate)) {
                continue;
            }
            if (!isTerminalStatus(candidate.getStatus())) {
                continue;
            }

            int score = 0;
            List<String> reasons = new ArrayList<>(5);

            if (targetFp != null && targetFp.equals(normalize(candidate.getAlertFingerprint()))) {
                score += WEIGHT_FINGERPRINT;
                reasons.add("同一种故障");
            }
            if (targetService != null && targetService.equals(normalize(candidate.getServiceName()))) {
                score += WEIGHT_SERVICE;
                reasons.add("同一个服务");
            }
            if (targetProjectId != null && Objects.equals(targetProjectId, candidate.getTargetProjectId())) {
                score += WEIGHT_PROJECT;
                reasons.add("同一个项目");
            }
            if (targetDomain != null && targetDomain.equals(normalize(candidate.getFaultDomain()))) {
                score += WEIGHT_FAULT_DOMAIN;
                reasons.add("同一类问题");
            }
            if (targetSeverity != null && targetSeverity.equals(normalize(candidate.getSeverity()))) {
                score += WEIGHT_SEVERITY;
                reasons.add("同等级");
            }

            if (score <= 0) {
                continue;
            }

            matched.add(new SimilarTicketView(
                    candidate.getTicketNo(),
                    candidate.getServiceName(),
                    candidate.getFaultDomain(),
                    candidate.getSeverity(),
                    candidate.getStatus(),
                    score,
                    List.copyOf(reasons),
                    truncateSummary(candidate.getRcaSummary(), MAX_SUMMARY_LENGTH),
                    candidate.getCreateTime(),
                    candidate.getUpdateTime()
            ));
        }

        matched.sort(Comparator
                .comparingInt(SimilarTicketView::score).reversed()
                .thenComparing(SimilarTicketView::updateTime, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(SimilarTicketView::createTime, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(SimilarTicketView::ticketNo, Comparator.nullsLast(Comparator.reverseOrder())));

        if (matched.size() <= safeLimit) {
            return matched;
        }
        return List.copyOf(matched.subList(0, safeLimit));
    }

    public static int clampLimit(int limit) {
        return Math.max(MIN_LIMIT, Math.min(limit, MAX_LIMIT));
    }

    public static boolean isTerminalStatus(String rawStatus) {
        String normalized = normalize(rawStatus);
        if (normalized == null) {
            return false;
        }
        try {
            return TicketStatus.valueOf(normalized).isTerminal();
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    public static String truncateSummary(String raw, int maxLen) {
        if (raw == null) {
            return null;
        }
        if (maxLen <= 0 || raw.isEmpty()) {
            return "";
        }
        int codePoints = raw.codePointCount(0, raw.length());
        if (codePoints <= maxLen) {
            return raw;
        }
        if (maxLen == 1) {
            return "…";
        }
        int endIndex = raw.offsetByCodePoints(0, maxLen - 1);
        return raw.substring(0, endIndex) + "…";
    }

    private OpsTicket loadTarget(String ticketNo) {
        if (ticketQueryCacheService != null) {
            return ticketQueryCacheService.getByTicketNoSafe(ticketNo);
        }
        String normalized = normalize(ticketNo);
        if (normalized == null) {
            throw new BizException(ErrorCode.TICKET_NOT_FOUND, "工单号不能为空");
        }
        OpsTicket ticket = opsTicketMapper.selectByTicketNo(normalized);
        if (ticket == null) {
            throw new BizException(ErrorCode.TICKET_NOT_FOUND, "工单不存在: ticketNo=" + normalized);
        }
        return ticket;
    }

    private static boolean isSelf(Long targetId, String targetNo, OpsTicket candidate) {
        if (targetId != null && targetId.equals(candidate.getId())) {
            return true;
        }
        return targetNo != null && targetNo.equals(normalize(candidate.getTicketNo()));
    }

    private static String normalize(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
