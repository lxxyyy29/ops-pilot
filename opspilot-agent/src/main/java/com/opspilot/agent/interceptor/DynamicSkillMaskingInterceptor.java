package com.opspilot.agent.interceptor;

import com.opspilot.agent.llm.LlmClient.LlmResponse;
import com.opspilot.agent.toolkit.ToolDefinition;
import com.opspilot.common.enums.FaultDomain;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 切面 A · Layer 3（order=300）：技能动态遮蔽层（Dynamic Skill Masking）
 * 按当前 Agent 角色所属故障域（DB/REDIS/MQ/APP），确定性过滤传给 LLM 的 Tools Schema：
 * 仅暴露同域工具 + 通用跨领域只读工具（domain == UNKNOWN），避免跨域幻觉并节省 Prompt Token。
 */
@Component
public class DynamicSkillMaskingInterceptor implements ModelCallInterceptor {

    private static final Logger log = LoggerFactory.getLogger(DynamicSkillMaskingInterceptor.class);

    @Override
    public int order() {
        return 300;
    }

    @Override
    public LlmResponse intercept(ModelCallContext context, ModelCallChain chain) {
        FaultDomain agentDomain = context.getSpec().domain();
        List<ToolDefinition> incoming = context.getEffectiveTools();

        if (agentDomain != null && agentDomain != FaultDomain.UNKNOWN && incoming != null && !incoming.isEmpty()) {
            List<ToolDefinition> masked = incoming.stream()
                    .filter(tool -> tool.domain() == agentDomain || tool.domain() == FaultDomain.UNKNOWN)
                    .toList();
            if (masked.size() != incoming.size()) {
                log.debug("技能动态遮蔽生效: agent={}, domain={}, before={}, after={}",
                        context.getSpec().agentName(), agentDomain, incoming.size(), masked.size());
            }
            context.setEffectiveTools(masked);
        }

        return chain.proceed(context);
    }
}
