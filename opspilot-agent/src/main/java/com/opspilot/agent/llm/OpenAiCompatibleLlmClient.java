package com.opspilot.agent.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.agent.toolkit.ToolDefinition;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 基于 OkHttp 的 OpenAI 兼容 Chat Completions + Function Calling 客户端（支持 DeepSeek / 通义 / OpenAI）
 */
@Component
public class OpenAiCompatibleLlmClient implements LlmClient {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleLlmClient.class);
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    private final LlmProperties properties;
    private final ObjectMapper objectMapper;
    private final OkHttpClient httpClient;

    public OpenAiCompatibleLlmClient(LlmProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(Math.max(10000L, properties.getReadTimeoutMs()), TimeUnit.MILLISECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .build();
    }

    @Override
    public LlmResponse chat(List<Map<String, Object>> messages, List<ToolDefinition> tools) {
        if (properties.getApiKey() == null || properties.getApiKey().isBlank()) {
            throw new BizException(ErrorCode.LLM_CALL_FAILED,
                    "OPSPILOT_LLM_API_KEY 未配置，无法调用大模型");
        }

        Map<String, Object> bodyMap = new LinkedHashMap<>();
        bodyMap.put("model", properties.getModel());
        bodyMap.put("temperature", 0.1);
        bodyMap.put("messages", messages);

        if (tools != null && !tools.isEmpty()) {
            List<Map<String, Object>> toolSchemas = new ArrayList<>();
            for (ToolDefinition tool : tools) {
                toolSchemas.add(tool.toOpenAiToolSchema());
            }
            bodyMap.put("tools", toolSchemas);
            bodyMap.put("tool_choice", "auto");
        }

        String endpoint = normalizeEndpoint(properties.getBaseUrl());
        long startNs = System.nanoTime();

        try {
            String requestJson = objectMapper.writeValueAsString(bodyMap);
            Request request = new Request.Builder()
                    .url(endpoint)
                    .header("Authorization", "Bearer " + properties.getApiKey().trim())
                    .header("Content-Type", "application/json")
                    .post(RequestBody.create(requestJson, JSON))
                    .build();

            try (Response response = httpClient.newCall(request).execute()) {
                long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
                String responseText = response.body() != null ? response.body().string() : "";

                if (!response.isSuccessful()) {
                    log.error("LLM HTTP 调用失败: status={}, latencyMs={}, body={}",
                            response.code(), latencyMs, truncate(responseText, 500));
                    throw new BizException(ErrorCode.LLM_CALL_FAILED,
                            "LLM 返回非 200 状态码: HTTP " + response.code());
                }

                return parseResponse(responseText, latencyMs);
            }
        } catch (BizException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new BizException(ErrorCode.LLM_CALL_FAILED,
                    "LLM 网络调用失败: " + ex.getMessage(), ex);
        }
    }

    private LlmResponse parseResponse(String responseText, long latencyMs) throws IOException {
        JsonNode root = objectMapper.readTree(responseText);
        JsonNode choices = root.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            throw new BizException(ErrorCode.LLM_CALL_FAILED, "LLM 响应缺少 choices 字段");
        }

        JsonNode message = choices.get(0).path("message");
        String content = message.path("content").isMissingNode() || message.path("content").isNull()
                ? ""
                : message.path("content").asText("");

        List<ToolCallRequest> toolCalls = new ArrayList<>();
        JsonNode toolCallsNode = message.path("tool_calls");
        if (toolCallsNode.isArray()) {
            for (JsonNode tc : toolCallsNode) {
                String id = tc.path("id").asText("");
                JsonNode fn = tc.path("function");
                String name = fn.path("name").asText("");
                String arguments = fn.path("arguments").asText("{}");
                toolCalls.add(new ToolCallRequest(id, name, arguments));
            }
        }

        JsonNode usage = root.path("usage");
        int promptTokens = usage.path("prompt_tokens").asInt(0);
        int completionTokens = usage.path("completion_tokens").asInt(0);

        return new LlmResponse(content, toolCalls, promptTokens, completionTokens, latencyMs);
    }

    private static String normalizeEndpoint(String baseUrl) {
        String trimmed = baseUrl == null ? "" : baseUrl.trim();
        if (trimmed.endsWith("/chat/completions")) {
            return trimmed;
        }
        return trimmed.endsWith("/") ? trimmed + "chat/completions" : trimmed + "/chat/completions";
    }

    private static String truncate(String s, int maxLen) {
        if (s == null || s.length() <= maxLen) {
            return s;
        }
        return s.substring(0, maxLen) + "...";
    }
}
