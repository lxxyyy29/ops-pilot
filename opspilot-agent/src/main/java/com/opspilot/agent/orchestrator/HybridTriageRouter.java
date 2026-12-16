package com.opspilot.agent.orchestrator;

import com.opspilot.agent.llm.LlmClient;
import com.opspilot.agent.llm.LlmClient.LlmResponse;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.common.enums.FaultDomain;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Stage 1 混合分诊路由器（HybridTriageRouter · 对齐设计基线 §4.2）：
 * 1. 规则预筛（毫秒级确定性路由）：解析工单声明域 + 告警指纹/报文关键词，支持单域精确路由及复合故障多域并发路由（如 [DB, REDIS]）。
 * 2. LLM TriageAgent 兜底：仅当规则完全无法命中（UNKNOWN）时，调一次极轻量的 LLM 分诊提取 1~2 个目标域；
 *    若 LLM 调用异常或仍无法识别，确定性降级为 [DB, APP] 基础双域排查，绝不阻断主链路。
 */
@Component
public class HybridTriageRouter {

    private static final Logger log = LoggerFactory.getLogger(HybridTriageRouter.class);

    private final LlmClient llmClient;

    public HybridTriageRouter(@Autowired(required = false) LlmClient llmClient) {
        this.llmClient = llmClient;
    }

    public record TriagePlan(
            List<FaultDomain> targetDomains,
            String routeSource,
            String initialHypothesis
    ) {
        public boolean isMultiDomain() {
            return targetDomains != null && targetDomains.size() > 1;
        }

        public FaultDomain primaryDomain() {
            return (targetDomains != null && !targetDomains.isEmpty())
                    ? targetDomains.get(0)
                    : FaultDomain.UNKNOWN;
        }
    }

    public TriagePlan route(OpsTicket ticket) {
        Set<FaultDomain> matched = new LinkedHashSet<>();

        // 1. 若工单显式声明了有效故障域，优先纳入主域
        FaultDomain declared = parseDeclaredDomain(ticket.getFaultDomain());
        if (declared != FaultDomain.UNKNOWN) {
            matched.add(declared);
        }

        // 2. 确定性规则关键词扫描（ASCII 缩写强制词边界匹配，避免 bloom 误命中 oom、flag 误命中 lag 等子串陷阱）
        String text = ((ticket.getAlertFingerprint() != null ? ticket.getAlertFingerprint() : "")
                + " " + (ticket.getAlertPayload() != null ? ticket.getAlertPayload() : "")).toLowerCase(Locale.ROOT);

        boolean hasRedis = containsAny(text, "redis", "bigkey", "大key", "slowlog", "缓存", "hotkey")
                || containsAsciiWord(text, "bloom");
        boolean hasDb = containsAny(text, "hikari", "mysql", "db_pool", "deadlock", "慢sql", "连接池")
                || containsAsciiWord(text, "sql")
                || (text.contains("慢查询") && !hasRedis);
        boolean hasMq = containsAny(text, "rocketmq", "consumerlag", "消息积压", "消费积压", "死信", "消费组")
                || containsAsciiWord(text, "mq")
                || containsAsciiWord(text, "lag")
                || containsAsciiWord(text, "dlq");
        boolean hasApp = containsAny(text, "nullpointer", "threadpool", "rejected", "fullgc", "线程池")
                || containsAsciiWord(text, "npe")
                || containsAsciiWord(text, "oom")
                || containsAsciiWord(text, "500");

        if (hasDb) {
            matched.add(FaultDomain.DB);
        }
        if (hasRedis) {
            matched.add(FaultDomain.REDIS);
        }
        if (hasMq) {
            matched.add(FaultDomain.MQ);
        }
        if (hasApp) {
            matched.add(FaultDomain.APP);
        }

        if (!matched.isEmpty()) {
            List<FaultDomain> domains = List.copyOf(matched);
            String hypothesis = domains.size() > 1
                    ? "检测到复合跨领域故障信号，启动多智能体并发取证 DAG: " + domains
                    : "规则预分诊命中单一故障域: " + domains.get(0);
            return new TriagePlan(domains, "RULE_ENGINE", hypothesis);
        }

        // 3. 规则未命中 -> 调用轻量 LLM TriageAgent 兜底分类（仅需极小开销，异常自动降级）
        List<FaultDomain> llmDomains = tryLlmTriage(ticket);
        if (!llmDomains.isEmpty()) {
            return new TriagePlan(llmDomains, "LLM_TRIAGE", "规则未命中，由 TriageAgent 语义分诊路由至: " + llmDomains);
        }

        // 4. 兜底安全网：默认拉起 DB + APP 双域并行初筛
        return new TriagePlan(
                List.of(FaultDomain.DB, FaultDomain.APP),
                "DEFAULT_FALLBACK",
                "未知复杂告警，默认启动 DB + APP 双域并发初筛"
        );
    }

    private List<FaultDomain> tryLlmTriage(OpsTicket ticket) {
        if (llmClient == null) {
            return List.of();
        }
        try {
            List<Map<String, Object>> messages = List.of(
                    Map.of("role", "system", "content",
                            "你是 AIOps 分诊路由器。根据告警内容判断最可能涉及的 1~2 个故障域，仅返回逗号分隔的域代码（可选值：DB, REDIS, MQ, APP），不要输出多余解释。"),
                    Map.of("role", "user", "content",
                            "服务=" + ticket.getServiceName()
                                    + ", 指纹=" + ticket.getAlertFingerprint()
                                    + ", 报文=" + ticket.getAlertPayload())
            );
            LlmResponse response = llmClient.chat(messages, List.of());
            String content = response != null && response.content() != null
                    ? response.content().toUpperCase(Locale.ROOT)
                    : "";
            Set<FaultDomain> parsed = new LinkedHashSet<>();
            for (FaultDomain domain : List.of(FaultDomain.DB, FaultDomain.REDIS, FaultDomain.MQ, FaultDomain.APP)) {
                if (content.contains(domain.name())) {
                    parsed.add(domain);
                }
            }
            return new ArrayList<>(parsed);
        } catch (Exception ex) {
            log.warn("LLM 语义分诊异常（降级走默认双域）: ticketId={}, err={}", ticket.getId(), ex.getMessage());
            return List.of();
        }
    }

    private static FaultDomain parseDeclaredDomain(String raw) {
        if (raw == null || raw.isBlank()) {
            return FaultDomain.UNKNOWN;
        }
        try {
            return FaultDomain.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return FaultDomain.UNKNOWN;
        }
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String needle : needles) {
            if (haystack.contains(needle)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsAsciiWord(String haystack, String word) {
        return Pattern.compile("(?<![a-z0-9])" + Pattern.quote(word) + "(?![a-z0-9])")
                .matcher(haystack)
                .find();
    }
}
