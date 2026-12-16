package com.opspilot.agent.hitl;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.agent.hitl.VerifierAgent.VerificationOutcome;
import com.opspilot.agent.interceptor.HitlActionGate;
import com.opspilot.agent.interceptor.ToolCallContext;
import com.opspilot.agent.toolkit.RemediationToolRegistry;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.entity.OpsTicketAction;
import com.opspilot.alert.mapper.OpsTicketActionMapper;
import com.opspilot.alert.service.AuditLogService;
import com.opspilot.alert.service.TicketStateMachineService;
import com.opspilot.alert.service.TicketStateMachineService.TransitionPatch;
import com.opspilot.common.enums.ApprovalStatus;
import com.opspilot.common.enums.StepType;
import com.opspilot.common.enums.TicketEventType;
import com.opspilot.common.enums.TicketStatus;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.common.mq.ApprovalTimeoutMessage;
import com.opspilot.common.mq.OpsPilotMqTopics;
import com.opspilot.common.spi.TargetRemediationPort.RemediationResult;
import com.opspilot.common.spi.TicketEventPublisher;
import com.opspilot.common.trace.TraceContext;
import com.opspilot.gov.delay.RocketMqDelayDispatcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * HITL 零信任高危审批与并发仲裁核心服务（严格对齐设计基线 §4.3）：
 * 1. 服务端固化：拦截到 highRisk=true 工具后，用雪花 ID 写入 ops_ticket_action（锁定 tool_name + tool_params_json），
 *    发射 hitl_card SSE 卡片，并投递 RocketMQ 15 分钟延时关单消息。
 * 2. 零信任双表短事务固定顺序 CAS 仲裁（审批 vs 驳回 vs 15min 延时关单）：
 *    Step A 先 CAS 更新 ops_ticket_action（强校验 ticket_id 防 IDOR + expire_time > NOW(3) 防过期放行）
 *    Step B 再 CAS 更新 ops_ticket（PENDING_APPROVAL -> EXECUTING / REJECTED / TIMEOUT_CLOSED）
 *    任意一步 affectedRows == 0 立即抛异常回滚整个短事务，确保 20 线程并发竞争仅 1 次成功且两表 100% 一致！
 * 3. 严禁事务内执行远程修复：短事务提交后，完全忽略前端参数，直接读取 DB 固化参数并过纵深白名单护栏执行，
 *    成功则转 VERIFYING 并触发 VerifierAgent 回归验证，失败则落 EXEC_FAILED 并释放活跃指纹。
 */
@Service
public class HitlActionService implements HitlActionGate {

    private static final Logger log = LoggerFactory.getLogger(HitlActionService.class);

    private final OpsTicketActionMapper actionMapper;
    private final TicketStateMachineService ticketService;
    private final RemediationToolRegistry remediationToolRegistry;
    private final VerifierAgent verifierAgent;
    private final RocketMqDelayDispatcher delayDispatcher;
    private final TicketEventPublisher eventPublisher;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate txTemplate;
    private final long approvalTtlMinutes;

    public HitlActionService(
            OpsTicketActionMapper actionMapper,
            TicketStateMachineService ticketService,
            RemediationToolRegistry remediationToolRegistry,
            VerifierAgent verifierAgent,
            @Autowired(required = false) RocketMqDelayDispatcher delayDispatcher,
            @Autowired(required = false) TicketEventPublisher eventPublisher,
            @Autowired(required = false) AuditLogService auditLogService,
            @Autowired(required = false) ObjectMapper objectMapper,
            @Qualifier("opspilotTransactionManager") PlatformTransactionManager transactionManager,
            @Value("${opspilot.hitl.approval-ttl-minutes:15}") long approvalTtlMinutes) {
        this.actionMapper = actionMapper;
        this.ticketService = ticketService;
        this.remediationToolRegistry = remediationToolRegistry;
        this.verifierAgent = verifierAgent;
        this.delayDispatcher = delayDispatcher;
        this.eventPublisher = eventPublisher;
        this.auditLogService = auditLogService;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.txTemplate = new TransactionTemplate(transactionManager);
        this.approvalTtlMinutes = Math.max(1L, approvalTtlMinutes);
    }

    public record HitlDecisionResult(
            Long actionId,
            Long ticketId,
            String decision,
            String actionStatus,
            String ticketStatus,
            String toolName,
            String executeResult,
            VerificationOutcome verification
    ) {
    }

    // ==================== 1. 切面 B 第 5 层回调：固化高危动作 + 投递延时关单 ====================

    @Override
    public HitlSuspensionResult suspendHighRiskTool(ToolCallContext context) {
        Long ticketId = context.getAgentContext().ticketId();
        String toolName = context.getToolDefinition().name();
        String frozenParams = normalizeJson(context.getRequest().argumentsJson());
        String riskLevel = "killSlowQuery".equals(toolName) ? "CRITICAL" : "HIGH";

        OpsTicketAction action = createPendingAction(ticketId, toolName, frozenParams, riskLevel,
                Duration.ofMinutes(approvalTtlMinutes));

        return new HitlSuspensionResult(
                action.getId(),
                riskLevel,
                "已固化高危审批单 actionId=" + action.getId()
                        + "（工具=" + toolName + "，有效期 " + approvalTtlMinutes + " 分钟），等待人工审批"
        );
    }

    /**
     * 创建服务端固化的高危审批单（发射 hitl_card SSE + 落审计 + 投递 RocketMQ 延时关单消息）
     */
    public OpsTicketAction createPendingAction(
            Long ticketId,
            String toolName,
            String frozenParamsJson,
            String riskLevel,
            Duration ttl) {
        Duration effectiveTtl = ttl != null ? ttl : Duration.ofMinutes(approvalTtlMinutes);
        long actionId = IdWorker.getId();
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime expireAt = now.plus(effectiveTtl);

        OpsTicketAction action = new OpsTicketAction();
        action.setId(actionId);
        action.setTicketId(ticketId);
        action.setToolName(toolName);
        action.setToolParamsJson(normalizeJson(frozenParamsJson));
        action.setRiskLevel(riskLevel != null ? riskLevel : "HIGH");
        action.setApprovalStatus(ApprovalStatus.WAITING.name());
        action.setExpireTime(expireAt);
        action.setCreateTime(now);
        action.setUpdateTime(now);
        actionMapper.insert(action);

        Map<String, Object> cardPayload = new LinkedHashMap<>();
        cardPayload.put("actionId", actionId);
        cardPayload.put("ticketId", ticketId);
        cardPayload.put("toolName", toolName);
        cardPayload.put("toolParamsJson", action.getToolParamsJson());
        cardPayload.put("riskLevel", action.getRiskLevel());
        cardPayload.put("approvalStatus", ApprovalStatus.WAITING.name());
        cardPayload.put("expireTime", expireAt.toString());

        if (eventPublisher != null) {
            eventPublisher.publish(ticketId, TicketEventType.HITL_CARD, "HitlGate", cardPayload);
        }
        recordAudit(ticketId, "HitlGate", cardPayload, 0L);

        if (delayDispatcher != null) {
            delayDispatcher.dispatchAfter(
                    OpsPilotMqTopics.APPROVAL_TIMEOUT_TOPIC,
                    "HITL_TIMEOUT:" + actionId,
                    new ApprovalTimeoutMessage(actionId, ticketId, TraceContext.getTraceId()),
                    effectiveTtl
            );
        }

        log.warn("HITL 高危动作已服务端固化: actionId={}, ticketId={}, tool={}, expireAt={}",
                actionId, ticketId, toolName, expireAt);
        return action;
    }

    // ==================== 2. 零信任人工审批 / 驳回（双表短事务固定顺序 CAS + 事务外执行） ====================

    public HitlDecisionResult decide(
            Long ticketId,
            Long actionId,
            String rawDecision,
            String approver,
            String reason) {
        if (rawDecision == null || rawDecision.isBlank()) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "decision 不能为空（仅允许 APPROVE 或 REJECT）");
        }
        String decision = rawDecision.trim().toUpperCase(Locale.ROOT);
        if (!"APPROVE".equals(decision) && !"REJECT".equals(decision)) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "非法审批决策: " + rawDecision);
        }
        String operator = (approver != null && !approver.isBlank()) ? approver.trim() : "oncall-sre";
        String effectiveReason = (reason != null && !reason.isBlank()) ? reason.trim() : "";

        // 1. 短事务固定顺序双表 CAS：先 ops_ticket_action -> 再 ops_ticket（严禁在事务内执行远程修复！）
        OpsTicketAction frozenAction = txTemplate.execute(status -> {
            if ("APPROVE".equals(decision)) {
                int actionRows = actionMapper.casApprove(actionId, ticketId, operator);
                if (actionRows == 0) {
                    throw new BizException(ErrorCode.HITL_ACTION_CONFLICT,
                            "审批失败：审批单不存在、归属工单不匹配(防IDOR)、已处理或已过期: actionId=" + actionId);
                }
                ticketService.transition(
                        ticketId,
                        TicketStatus.PENDING_APPROVAL,
                        TicketStatus.EXECUTING,
                        TransitionPatch.executing("值班人 " + operator + " 批准高危修复 actionId=" + actionId)
                );
            } else {
                String rejectReason = effectiveReason.isEmpty() ? "值班人人工驳回" : effectiveReason;
                int actionRows = actionMapper.casReject(actionId, ticketId, operator, rejectReason);
                if (actionRows == 0) {
                    throw new BizException(ErrorCode.HITL_ACTION_CONFLICT,
                            "驳回失败：审批单不存在、归属工单不匹配(防IDOR)、已处理或已过期: actionId=" + actionId);
                }
                ticketService.transition(
                        ticketId,
                        TicketStatus.PENDING_APPROVAL,
                        TicketStatus.REJECTED,
                        TransitionPatch.terminal(null, "值班人 " + operator + " 驳回高危修复：" + rejectReason)
                );
            }
            return actionMapper.selectById(actionId);
        });

        if (frozenAction == null) {
            throw new BizException(ErrorCode.HITL_ACTION_CONFLICT, "审批单读取失败: actionId=" + actionId);
        }

        // 驳回路径到此终结
        if ("REJECT".equals(decision)) {
            recordAudit(ticketId, "HitlApproval", Map.of(
                    "actionId", actionId,
                    "decision", "REJECT",
                    "approver", operator,
                    "reason", effectiveReason
            ), 0L);
            return new HitlDecisionResult(
                    actionId, ticketId, "REJECT", ApprovalStatus.REJECTED.name(),
                    TicketStatus.REJECTED.name(), frozenAction.getToolName(), null, null
            );
        }

        // 2. 短事务已提交 -> 事务外零信任执行（只使用从 MySQL 读出的服务端固化 tool_name 与 tool_params_json！）
        return executeApprovedActionOutsideTx(ticketId, frozenAction, operator);
    }

    private HitlDecisionResult executeApprovedActionOutsideTx(
            Long ticketId,
            OpsTicketAction frozenAction,
            String operator) {
        long startMs = System.currentTimeMillis();
        Long actionId = frozenAction.getId();
        String toolName = frozenAction.getToolName();
        String frozenParams = frozenAction.getToolParamsJson();

        try {
            OpsTicket ticket = ticketService.getById(ticketId);
            validateProjectOwnershipIfNeeded(ticket, toolName, frozenParams);

            RemediationResult remResult = remediationToolRegistry.executeFrozenTool(toolName, frozenParams);
            long costMs = System.currentTimeMillis() - startMs;

            if (!remResult.success()) {
                return handleExecutionFailure(ticketId, frozenAction, operator,
                        remResult.actionSummary() + ": " + remResult.detail(), costMs);
            }

            String execText = remResult.actionSummary() + " | " + remResult.detail();
            actionMapper.markExecuted(actionId, execText);

            OpsTicket verifyingTicket = ticketService.transition(
                    ticketId,
                    TicketStatus.EXECUTING,
                    TicketStatus.VERIFYING,
                    TransitionPatch.verifying("高危修复 " + toolName + " 执行成功，进入回归验证")
            );

            recordAudit(ticketId, "HitlExecutor", Map.of(
                    "actionId", actionId,
                    "approver", operator,
                    "toolName", toolName,
                    "frozenParams", frozenParams,
                    "result", execText,
                    "success", true
            ), costMs);

            // 3. 触发 Stage 4 VerifierAgent 确定性回归验证
            VerificationOutcome verification = verifierAgent.verifyAfterRemediation(
                    verifyingTicket, frozenAction, remResult);

            return new HitlDecisionResult(
                    actionId,
                    ticketId,
                    "APPROVE",
                    ApprovalStatus.EXECUTED.name(),
                    verification.finalTicketStatus(),
                    toolName,
                    execText,
                    verification
            );
        } catch (Exception ex) {
            long costMs = System.currentTimeMillis() - startMs;
            log.error("HITL 零信任修复执行失败: ticketId={}, actionId={}, tool={}, err={}",
                    ticketId, actionId, toolName, ex.getMessage());
            return handleExecutionFailure(ticketId, frozenAction, operator, ex.getMessage(), costMs);
        }
    }

    private HitlDecisionResult handleExecutionFailure(
            Long ticketId,
            OpsTicketAction frozenAction,
            String operator,
            String errorDetail,
            long costMs) {
        String safeErr = errorDetail != null ? errorDetail : "unknown execution error";
        String shortReason = safeErr.length() > 240 ? safeErr.substring(0, 240) : safeErr;
        actionMapper.markFailed(frozenAction.getId(), shortReason, safeErr);

        OpsTicket failedTicket = ticketService.transition(
                ticketId,
                TicketStatus.EXECUTING,
                TicketStatus.EXEC_FAILED,
                TransitionPatch.terminal(null, "高危修复执行失败（已通知人工接管）：" + shortReason)
        );

        if (eventPublisher != null) {
            eventPublisher.publish(ticketId, TicketEventType.ERROR, "HitlExecutor", Map.of(
                    "actionId", frozenAction.getId(),
                    "toolName", frozenAction.getToolName(),
                    "error", safeErr
            ));
        }
        recordAudit(ticketId, "HitlExecutor", Map.of(
                "actionId", frozenAction.getId(),
                "approver", operator,
                "toolName", frozenAction.getToolName(),
                "success", false,
                "error", safeErr
        ), costMs);

        return new HitlDecisionResult(
                frozenAction.getId(),
                ticketId,
                "APPROVE",
                ApprovalStatus.FAILED.name(),
                failedTicket.getStatus(),
                frozenAction.getToolName(),
                safeErr,
                null
        );
    }

    // ==================== 3. RocketMQ 15min 延时关单 / 巡检兜底超时仲裁 ====================

    /**
     * 审批超时自动关单（与人工审批采用完全相同的短事务固定锁序 Step A -> Step B，彻底消除死锁与状态分裂）：
     * @return true 表示本次成功执行超时关单；false 表示已被人工先一步审批/驳回（幂等忽略）
     */
    public boolean handleApprovalTimeout(Long actionId, Long ticketId) {
        Boolean closed = txTemplate.execute(status -> {
            int actionRows = actionMapper.casExpire(actionId, ticketId, "审批超过时限未处理，系统自动超时关单");
            if (actionRows == 0) {
                return false;
            }
            try {
                ticketService.transition(
                        ticketId,
                        TicketStatus.PENDING_APPROVAL,
                        TicketStatus.TIMEOUT_CLOSED,
                        TransitionPatch.terminal(null, "HITL 审批超时自动关单 actionId=" + actionId)
                );
                return true;
            } catch (BizException ex) {
                // 若工单已被并发变更为其他态，显式回滚 Step A 保持两表绝对一致
                status.setRollbackOnly();
                log.info("超时关单发现工单状态已变更，回滚并幂等跳过: actionId={}, ticketId={}, msg={}",
                        actionId, ticketId, ex.getMessage());
                return false;
            }
        });

        boolean success = Boolean.TRUE.equals(closed);
        if (success) {
            recordAudit(ticketId, "ApprovalTimeout", Map.of(
                    "actionId", actionId,
                    "result", "TIMEOUT_CLOSED"
            ), 0L);
            log.warn("HITL 审批超时自动关单完成: actionId={}, ticketId={}", actionId, ticketId);
        }
        return success;
    }

    public List<OpsTicketAction> listActionsByTicket(Long ticketId) {
        return actionMapper.selectByTicketId(ticketId);
    }

    public OpsTicketAction getActionById(Long actionId) {
        return actionMapper.selectById(actionId);
    }

    public List<OpsTicketAction> findExpiredWaitingActions(int limit) {
        return actionMapper.selectExpiredWaitingActions(Math.max(1, Math.min(limit, 100)));
    }

    private void validateProjectOwnershipIfNeeded(OpsTicket ticket, String toolName, String frozenParams) {
        if (!RemediationToolRegistry.isProjectRemediationTool(toolName)) {
            return;
        }
        if (ticket.getTargetProjectId() == null) {
            throw new BizException(ErrorCode.REMEDIATION_WHITELIST_BLOCKED,
                    "跨项目越权拦截：非外部项目工单禁止执行通用项目自愈工具 " + toolName);
        }
        try {
            JsonNode args = objectMapper.readTree(frozenParams != null && !frozenParams.isBlank() ? frozenParams : "{}");
            if (!args.hasNonNull("projectId")) {
                throw new BizException(ErrorCode.REMEDIATION_WHITELIST_BLOCKED,
                        "固化参数缺少 projectId，拒绝执行 " + toolName);
            }
            long paramProjectId = args.path("projectId").asLong(-1L);
            if (paramProjectId != ticket.getTargetProjectId()) {
                throw new BizException(ErrorCode.REMEDIATION_WHITELIST_BLOCKED,
                        "跨项目越权拦截：审批参数 projectId=" + paramProjectId
                                + " 与工单归属项目 targetProjectId=" + ticket.getTargetProjectId() + " 不一致");
            }
        } catch (BizException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BizException(ErrorCode.REMEDIATION_WHITELIST_BLOCKED,
                    "固化参数 JSON 校验失败，拒绝执行: " + ex.getMessage());
        }
    }

    private void recordAudit(Long ticketId, String agentName, Map<String, Object> detail, long costMs) {
        if (auditLogService != null) {
            auditLogService.record(
                    ticketId,
                    TraceContext.getTraceId(),
                    agentName,
                    90,
                    StepType.HITL,
                    0,
                    0,
                    detail,
                    costMs
            );
        }
    }

    private static String normalizeJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return "{}";
        }
        return raw.trim();
    }
}
