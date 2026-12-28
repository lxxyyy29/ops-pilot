package com.opspilot.service;

import com.opspilot.alert.cache.TicketQueryCacheService;
import com.opspilot.alert.entity.OpsActionItem;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.mapper.OpsActionItemMapper;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.service.PostmortemService.PostmortemReport;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 复盘行动项跟踪服务（v1.15.0）：
 * - 支持手动创建、从复盘报告一键去重落表、状态切换（DONE 写 done_at、OPEN 清 done_at）与负责人/期限更新；
 * - 对外仅输出 10 个白名单字段，不暴露任何原始载荷或内部指纹。
 */
@Service
public class ActionItemService {

    public static final String STATUS_OPEN = "OPEN";
    public static final String STATUS_DONE = "DONE";
    public static final String SOURCE_POSTMORTEM = "POSTMORTEM";
    public static final String SOURCE_MANUAL = "MANUAL";
    public static final int MAX_TITLE_LENGTH = 200;
    public static final int MAX_OWNER_LENGTH = 64;

    private final OpsActionItemMapper actionItemMapper;
    private final TicketQueryCacheService ticketCache;
    private final PostmortemService postmortemService;

    public ActionItemService(
            OpsActionItemMapper actionItemMapper,
            TicketQueryCacheService ticketCache,
            PostmortemService postmortemService) {
        this.actionItemMapper = actionItemMapper;
        this.ticketCache = ticketCache;
        this.postmortemService = postmortemService;
    }

    /**
     * 对外安全视图：严格 10 个白名单字段。
     */
    public record ActionItemView(
            Long id,
            String ticketNo,
            String title,
            String owner,
            LocalDate dueDate,
            String status,
            String source,
            LocalDateTime createdAt,
            LocalDateTime updatedAt,
            LocalDateTime doneAt
    ) {
    }

    public record PatchActionItemCommand(
            String status,
            boolean ownerPresent,
            String owner,
            boolean dueDatePresent,
            LocalDate dueDate
    ) {
    }

    public record FromPostmortemResult(
            int createdCount,
            int skippedCount,
            List<ActionItemView> items
    ) {
    }

    public List<ActionItemView> listByTicketNo(String ticketNo) {
        OpsTicket ticket = requireTicket(ticketNo);
        return toViews(actionItemMapper.selectByTicketNo(ticket.getTicketNo()));
    }

    public ActionItemView createManual(String ticketNo, String title, String owner, LocalDate dueDate) {
        OpsTicket ticket = requireTicket(ticketNo);
        String cleanTitle = validateAndNormalizeTitle(title);
        String cleanOwner = validateAndNormalizeOwner(owner);
        if (actionItemMapper.selectByTicketNoAndTitle(ticket.getTicketNo(), cleanTitle) != null) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "该工单已存在相同标题的事项");
        }

        LocalDateTime now = nowMillis();
        OpsActionItem entity = new OpsActionItem();
        entity.setTicketNo(ticket.getTicketNo());
        entity.setTitle(cleanTitle);
        entity.setOwner(cleanOwner);
        entity.setDueDate(dueDate);
        entity.setStatus(STATUS_OPEN);
        entity.setSource(SOURCE_MANUAL);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        entity.setDoneAt(null);
        try {
            actionItemMapper.insert(entity);
        } catch (DuplicateKeyException ex) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "该工单已存在相同标题的事项");
        }
        return toView(entity);
    }

    public ActionItemView updateItem(Long id, PatchActionItemCommand command) {
        if (id == null || id <= 0) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "事项编号不合法");
        }
        OpsActionItem existing = actionItemMapper.selectById(id);
        if (existing == null) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "行动项不存在: id=" + id);
        }
        applyPatch(existing, command, nowMillis());
        actionItemMapper.updateMutableFields(
                existing.getId(),
                existing.getOwner(),
                existing.getDueDate(),
                existing.getStatus(),
                existing.getUpdatedAt(),
                existing.getDoneAt());
        return toView(existing);
    }

    public FromPostmortemResult importFromPostmortem(String ticketNo) {
        OpsTicket ticket = requireTicket(ticketNo);
        PostmortemReport report = postmortemService.generate(ticket.getTicketNo());
        List<String> rawItems = report == null || report.actionItems() == null ? List.of() : report.actionItems();

        Set<String> seenKeys = new HashSet<>();
        for (OpsActionItem existing : safeList(actionItemMapper.selectByTicketNo(ticket.getTicketNo()))) {
            String key = dedupKey(existing.getTitle());
            if (!key.isEmpty()) {
                seenKeys.add(key);
            }
        }

        int created = 0;
        int skipped = 0;
        LocalDateTime now = nowMillis();

        for (String raw : rawItems) {
            String normalizedTitle = normalizePostmortemTitle(raw);
            if (normalizedTitle == null) {
                skipped++;
                continue;
            }
            String key = dedupKey(normalizedTitle);
            if (!seenKeys.add(key)) {
                skipped++;
                continue;
            }

            OpsActionItem entity = new OpsActionItem();
            entity.setTicketNo(ticket.getTicketNo());
            entity.setTitle(normalizedTitle);
            entity.setOwner(null);
            entity.setDueDate(null);
            entity.setStatus(STATUS_OPEN);
            entity.setSource(SOURCE_POSTMORTEM);
            entity.setCreatedAt(now);
            entity.setUpdatedAt(now);
            entity.setDoneAt(null);
            try {
                actionItemMapper.insert(entity);
                created++;
            } catch (DuplicateKeyException ex) {
                skipped++;
            }
        }

        List<ActionItemView> latest = toViews(actionItemMapper.selectByTicketNo(ticket.getTicketNo()));
        return new FromPostmortemResult(created, skipped, latest);
    }

    /**
     * 纯函数：应用状态流转与负责人/期限补丁。DONE 写 doneAt（已为 DONE 则保留原时间），OPEN 清 doneAt。
     */
    public static void applyPatch(OpsActionItem item, PatchActionItemCommand command, LocalDateTime now) {
        if (item == null || command == null) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "更新参数不能为空");
        }
        if (command.status() != null) {
            String targetStatus = command.status().trim().toUpperCase(Locale.ROOT);
            if (!STATUS_OPEN.equals(targetStatus) && !STATUS_DONE.equals(targetStatus)) {
                throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "状态仅支持 OPEN 或 DONE");
            }
            if (STATUS_DONE.equals(targetStatus)) {
                boolean wasDone = STATUS_DONE.equalsIgnoreCase(item.getStatus());
                item.setStatus(STATUS_DONE);
                if (!wasDone || item.getDoneAt() == null) {
                    item.setDoneAt(now);
                }
            } else {
                item.setStatus(STATUS_OPEN);
                item.setDoneAt(null);
            }
        }
        if (command.ownerPresent()) {
            item.setOwner(validateAndNormalizeOwner(command.owner()));
        }
        if (command.dueDatePresent()) {
            item.setDueDate(command.dueDate());
        }
        item.setUpdatedAt(now);
    }

    public static String validateAndNormalizeTitle(String rawTitle) {
        String collapsed = collapseText(rawTitle);
        if (collapsed == null) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "请填写事项标题");
        }
        int codePoints = collapsed.codePointCount(0, collapsed.length());
        if (codePoints > MAX_TITLE_LENGTH) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "事项标题不能超过 " + MAX_TITLE_LENGTH + " 字");
        }
        return collapsed;
    }

    public static String normalizePostmortemTitle(String rawTitle) {
        String collapsed = collapseText(rawTitle);
        if (collapsed == null) {
            return null;
        }
        int codePoints = collapsed.codePointCount(0, collapsed.length());
        if (codePoints <= MAX_TITLE_LENGTH) {
            return collapsed;
        }
        int endIndex = collapsed.offsetByCodePoints(0, MAX_TITLE_LENGTH - 1);
        return collapsed.substring(0, endIndex) + "…";
    }

    public static String validateAndNormalizeOwner(String rawOwner) {
        String collapsed = collapseText(rawOwner);
        if (collapsed == null) {
            return null;
        }
        int codePoints = collapsed.codePointCount(0, collapsed.length());
        if (codePoints > MAX_OWNER_LENGTH) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "负责人不能超过 " + MAX_OWNER_LENGTH + " 字");
        }
        return collapsed;
    }

    private OpsTicket requireTicket(String ticketNo) {
        String normalized = collapseText(ticketNo);
        if (normalized == null) {
            throw new BizException(ErrorCode.TICKET_NOT_FOUND, "工单号不能为空");
        }
        return ticketCache.getByTicketNoSafe(normalized);
    }

    private static List<ActionItemView> toViews(List<OpsActionItem> rows) {
        return safeList(rows).stream().map(ActionItemService::toView).toList();
    }

    private static ActionItemView toView(OpsActionItem item) {
        return new ActionItemView(
                item.getId(),
                item.getTicketNo(),
                item.getTitle(),
                item.getOwner(),
                item.getDueDate(),
                item.getStatus(),
                item.getSource(),
                item.getCreatedAt(),
                item.getUpdatedAt(),
                item.getDoneAt());
    }

    private static String collapseText(String raw) {
        if (raw == null) {
            return null;
        }
        String clean = raw.replaceAll("[\\r\\n\\t]+", " ").replaceAll("\\s{2,}", " ").trim();
        return clean.isEmpty() ? null : clean;
    }

    private static String dedupKey(String title) {
        String collapsed = collapseText(title);
        return collapsed == null ? "" : collapsed.toLowerCase(Locale.ROOT);
    }

    private static LocalDateTime nowMillis() {
        return LocalDateTime.now().truncatedTo(ChronoUnit.MILLIS);
    }

    private static <T> List<T> safeList(List<T> list) {
        return list == null ? List.of() : list;
    }
}
