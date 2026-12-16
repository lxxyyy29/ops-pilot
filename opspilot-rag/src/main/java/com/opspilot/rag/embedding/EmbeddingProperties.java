package com.opspilot.rag.embedding;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "opspilot.rag.embedding")
public class EmbeddingProperties {

    private String baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1";

    private String apiKey = "";

    private String model = "text-embedding-v3";

    private int dimensions = 1024;
}
