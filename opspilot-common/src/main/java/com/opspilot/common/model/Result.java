package com.opspilot.common.model;

import com.opspilot.common.exception.ErrorCode;
import com.opspilot.common.trace.TraceContext;

/**
 * 统一 REST 响应封装
 */
public record Result<T>(
        int code,
        String message,
        T data,
        String traceId,
        long timestamp
) {
    public static <T> Result<T> ok(T data) {
        return new Result<>(
                ErrorCode.SUCCESS.getCode(),
                ErrorCode.SUCCESS.getMessage(),
                data,
                TraceContext.getTraceId(),
                System.currentTimeMillis()
        );
    }

    public static <T> Result<T> fail(ErrorCode errorCode) {
        return fail(errorCode, errorCode.getMessage());
    }

    public static <T> Result<T> fail(ErrorCode errorCode, String detailMessage) {
        return new Result<>(
                errorCode.getCode(),
                detailMessage,
                null,
                TraceContext.getTraceId(),
                System.currentTimeMillis()
        );
    }
}
