package com.opspilot.common.spi;

import java.util.Map;

/**
 * 语言无关的通用信号模型：任何技术栈只要能输出标准格式（OTLP / JSON 日志 /
 * Prometheus 文本 / HTTP 健康检查 / 通用 Webhook），都归一成这一结构进入证据链。
 * 语言专属堆栈解析降级为可选插件，不再是接入前提。
 */
public record UniversalSignal(
        String source,        // otlp | jsonlog | prometheus | health | webhook | docker | k8s
        String serviceName,
        String severity,      // DEBUG/INFO/WARN/ERROR/FATAL/UNKNOWN
        String message,
        String timestamp,     // ISO-8601 或原始时间戳字符串，可空
        Map<String, String> attributes  // 已脱敏的附加字段（traceId、metric 名与值等）
) {}
