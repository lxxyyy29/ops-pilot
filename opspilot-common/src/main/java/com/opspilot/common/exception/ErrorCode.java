package com.opspilot.common.exception;

/**
 * 分段错误码规范：
 * 1xxxx 告警与工单 | 2xxxx RAG 知识库 | 3xxxx Agent 与 HITL | 4xxxx 限流与熔断 | 5xxxx 靶场与系统
 */
public enum ErrorCode {

    SUCCESS(0, "ok"),

    // 1xxxx 告警与工单
    INVALID_ALERT_PAYLOAD(10001, "告警报文参数不合法"),
    TICKET_NOT_FOUND(10002, "工单不存在"),
    INVALID_STATE_TRANSITION(10003, "非法的工单状态跃迁"),
    STATE_CONCURRENT_CONFLICT(10004, "工单状态并发冲突，请刷新重试"),
    PROJECT_NOT_FOUND(10005, "目标接入项目不存在"),
    PROJECT_KEY_CONFLICT(10006, "项目标识 projectKey 已存在"),
    PROJECT_HEALTHY(10007, "目标项目当前拓扑健康，无需深度诊断"),

    // 2xxxx RAG 知识库
    SOP_DUPLICATE_UPLOAD(20001, "重复的 SOP 文档（SHA-256 已存在）"),
    SOP_INGEST_FAILED(20002, "SOP 文档解析或向量入库失败"),

    // 3xxxx Agent 与 HITL
    LLM_CALL_FAILED(30001, "大模型接口调用失败"),
    TOOL_PERMISSION_DENIED(30002, "当前 Agent 无权调用该工具"),
    EVIDENCE_MISSING(30003, "缺少有效取证台账，禁止输出根因结论"),
    HITL_ACTION_CONFLICT(30004, "审批单已处理、已过期或归属工单不匹配"),
    REMEDIATION_WHITELIST_BLOCKED(30005, "修复参数未通过安全白名单校验"),
    PROJECT_SECURITY_BLOCKED(30006, "项目路径、容器名或远端地址未通过安全白名单校验"),

    // 4xxxx 限流与熔断治理
    LLM_RATE_LIMITED(40001, "大模型并发配额紧张，请求已限流或超时"),
    LLM_CIRCUIT_OPEN(40002, "大模型熔断器已打开，触发降级策略"),

    // 5xxxx 靶场与系统
    SIMULATOR_BUSY(50001, "故障靶场线程池或连接池已打满"),
    INTERNAL_ERROR(50000, "系统内部异常");

    private final int code;
    private final String message;

    ErrorCode(int code, String message) {
        this.code = code;
        this.message = message;
    }

    public int getCode() {
        return code;
    }

    public String getMessage() {
        return message;
    }
}
