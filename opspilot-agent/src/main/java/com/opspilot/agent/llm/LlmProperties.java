package com.opspilot.agent.llm;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 大模型接入配置（映射 application.yml 中的 opspilot.llm.*）
 */
@Data
@Component
@ConfigurationProperties(prefix = "opspilot.llm")
public class LlmProperties {

    private String baseUrl = "https://api.deepseek.com/v1";

    private String apiKey = "";

    private String model = "deepseek-chat";

    private long firstTokenTimeoutMs = 5000L;

    private long readTimeoutMs = 30000L;
}
