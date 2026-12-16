package com.opspilot.agent.interceptor;

import com.opspilot.agent.llm.LlmClient.LlmResponse;
import com.opspilot.agent.toolkit.EvidenceLedger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * 切面 A · Layer 4（order=400）：确定性证据防线校验层（Anti-Hallucination Evidence Guard）
 * 当模型准备输出最终 RCA 结论（无 toolCalls）且当前步数仍有余量时，强制执行三道确定性校验：
 * 1. 台账非空校验：禁止未调用任何只读探针就凭空编造根因；
 * 2. 伪造引用 ID 校验：若文本中引用了台账里不存在的 [EV-99] 等虚假编号，100% 拦截打回；
 * 3. 显式证据引用校验：台账已有真实证据但报告未显式引用任一有效 [EV-x]，打回要求注明证据出处。
 */
@Component
public class EvidenceGuardModelInterceptor implements ModelCallInterceptor {

    private static final Logger log = LoggerFactory.getLogger(EvidenceGuardModelInterceptor.class);

    @Override
    public int order() {
        return 400;
    }

    @Override
    public LlmResponse intercept(ModelCallContext context, ModelCallChain chain) {
        LlmResponse response = chain.proceed(context);
        if (response == null || response.hasToolCalls()) {
            return response;
        }

        EvidenceLedger ledger = context.getAgentContext().evidenceLedger();
        boolean hasAvailableTools = context.getEffectiveTools() != null && !context.getEffectiveTools().isEmpty();
        boolean canRetry = context.getStepNo() < context.getMaxSteps();
        String content = response.content() != null ? response.content().trim() : "";

        // 1. 无证据直接下结论 -> 拦截打回
        if (ledger.isEmpty() && hasAvailableTools && canRetry) {
            log.warn("证据防线拦截无证据 RCA: ticketId={}, agent={}, step={}",
                    context.getAgentContext().ticketId(), context.getSpec().agentName(), context.getStepNo());
            context.markRejectedByGuard(
                    "【系统确定性护栏拦截】当前证据台账为空，严禁凭空猜测根因！请先调用至少一个只读探针工具获取真实证据，再结合证据编号 [EV-x] 输出根因结论。");
            return response;
        }

        // 2. 伪造不存在的 [EV-x] 编号 -> 拦截打回
        if (!ledger.isEmpty() && canRetry) {
            List<String> invalidRefs = ledger.findInvalidReferences(content);
            if (!invalidRefs.isEmpty()) {
                Set<String> validIds = ledger.allIds();
                log.warn("证据防线拦截伪造 EV 引用: ticketId={}, invalid={}, valid={}",
                        context.getAgentContext().ticketId(), invalidRefs, validIds);
                context.markRejectedByGuard(
                        "【系统确定性护栏拦截】检测到你在结论中引用了不存在的伪造证据编号 " + invalidRefs
                                + "！当前合法证据编号仅限 " + validIds + "，请严格依据真实证据重新输出根因结论。");
                return response;
            }

            // 3. 已有台账证据但结论完全未标注任何有效 [EV-x] -> 打回要求显式引用
            if (!ledger.hasAnyValidReference(content)) {
                Set<String> validIds = ledger.allIds();
                log.warn("证据防线拦截未标注引用 ID 的 RCA: ticketId={}, valid={}",
                        context.getAgentContext().ticketId(), validIds);
                context.markRejectedByGuard(
                        "【系统确定性护栏拦截】当前已收集真实证据 " + validIds
                                + "，但你的结论中未显式标注任何有效 [EV-x] 编号。请在根因分析中明确引用至少一个真实证据编号（如 [EV-1]）。");
            }
        }

        return response;
    }
}
