package com.opspilot.config;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;

/**
 * Long 序列化策略（精准防精度丢失，而非一刀切全部转字符串）：
 * - 落在 JS Number 安全整数范围（±9007199254740991，即 2^53 - 1）内的 Long 仍输出数字，
 *   保持工单 ID / 事件 ID / 计数 / expiresIn 等既有前端 number 类型契约不变；
 * - 超出安全范围的 19 位雪花 ID（如 MyBatis-Plus IdWorker 生成的 ops_ticket_action.id）输出字符串，
 *   避免浏览器 JSON.parse 发生 IEEE-754 精度丢失导致审批 404。
 */
@Configuration
public class JacksonConfig {

    private static final long JS_MAX_SAFE_INTEGER = 9007199254740991L;

    public static class SafeLongSerializer extends JsonSerializer<Long> {

        @Override
        public void serialize(Long value, JsonGenerator gen, SerializerProvider serializers) throws IOException {
            if (value == null) {
                gen.writeNull();
                return;
            }
            long v = value;
            if (v >= -JS_MAX_SAFE_INTEGER && v <= JS_MAX_SAFE_INTEGER) {
                gen.writeNumber(v);
            } else {
                gen.writeString(Long.toString(v));
            }
        }
    }

    @Bean
    public Jackson2ObjectMapperBuilderCustomizer safeLongCustomizer() {
        SafeLongSerializer serializer = new SafeLongSerializer();
        return builder -> {
            builder.serializerByType(Long.class, serializer);
            builder.serializerByType(Long.TYPE, serializer);
        };
    }
}