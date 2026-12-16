package com.opspilot.agent.interceptor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.agent.toolkit.ToolDefinition;
import com.opspilot.common.enums.FaultDomain;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 切面 B · Layer 2（order=200）：域权限二次防越权层
 * 即使 LLM 出现幻觉、强行编造不在白名单内或属于其他故障域的 tool_name，服务端依然强制拦截拒绝！
 */
@Component
public class ToolDomainPermissionInterceptor implements ToolCallInterceptor {

    private static final Logger log = LoggerFactory.getLogger(ToolDomainPermissionInterceptor.class);

    private final ObjectMapper objectMapper;

    public ToolDomainPermissionInterceptor(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public int order() {
        return 200;
    }

    @Override
    public ToolExecutionOutcome intercept(ToolCallContext context, ToolCallChain chain) {
        String toolName = context.getRequest().name();
        ToolDefinition tool = context.getToolDefinition();

        if (tool == null || !context.getAllowedToolMap().containsKey(toolName)) {
            log.warn("域权限二次防越权拦截非法工具调用: agent={}, toolName={}",
                    context.getSpec().agentName(), toolName);
            String msg = "当前 Agent 无权调用工具: " + toolName;
            return ToolExecutionOutcome.denied(toolName, msg, toErrorJson("TOOL_PERMISSION_DENIED", msg));
        }

        FaultDomain agentDomain = context.getSpec().domain();
        if (agentDomain != null && agentDomain != FaultDomain.UNKNOWN
                && tool.domain() != FaultDomain.UNKNOWN
                && tool.domain() != agentDomain) {
            log.warn("跨域越权调用被拦截: agent={}, agentDomain={}, tool={}, toolDomain={}",
                    context.getSpec().agentName(), agentDomain, toolName, tool.domain());
            String msg = "工具 " + toolName + " 属于 " + tool.domain() + " 域，当前 " + agentDomain + " 专科 Agent 无权调用";
            return ToolExecutionOutcome.denied(toolName, msg, toErrorJson("TOOL_DOMAIN_MISMATCH", msg));
        }

        return chain.proceed(context);
    }

    private String toErrorJson(String code, String message) {
        try {
            return objectMapper.writeValueAsString(Map.of("error", code, "message", message));
        } catch (Exception ex) {
            return "{\"error\":\"" + code + "\"}";
        }
    }
}
