package com.opspilot.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证 Long 精准序列化：安全整数保持 number，19 位雪花 ID 输出 string。
 */
class JacksonConfigTest {

    private final ObjectMapper mapper;

    JacksonConfigTest() {
        Jackson2ObjectMapperBuilder builder = Jackson2ObjectMapperBuilder.json();
        new JacksonConfig().safeLongCustomizer().customize(builder);
        this.mapper = builder.build();
    }

    @Test
    void shouldKeepSafeIntegersAsNumbersAndStringifySnowflakeIds() throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ticketId", 42L);
        payload.put("count", 0L);
        payload.put("negativeSafe", -9007199254740991L);
        payload.put("snowflakeId", 1861234567890123457L);
        payload.put("primitiveLong", Long.MAX_VALUE);
        payload.put("nullable", null);

        JsonNode tree = mapper.readTree(mapper.writeValueAsString(payload));

        assertThat(tree.get("ticketId").isNumber()).isTrue();
        assertThat(tree.get("ticketId").asLong()).isEqualTo(42L);
        assertThat(tree.get("count").isNumber()).isTrue();
        assertThat(tree.get("negativeSafe").isNumber()).isTrue();
        assertThat(tree.get("snowflakeId").isTextual()).isTrue();
        assertThat(tree.get("snowflakeId").asText()).isEqualTo("1861234567890123457");
        assertThat(tree.get("primitiveLong").isTextual()).isTrue();
        assertThat(tree.get("primitiveLong").asText()).isEqualTo(String.valueOf(Long.MAX_VALUE));
        assertThat(tree.get("nullable").isNull()).isTrue();
    }
}