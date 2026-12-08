package com.opspilot.common.model;

import com.opspilot.common.exception.ErrorCode;

public record Result<T>(String code, String message, T data, String traceId) {

    public static <T> Result<T> ok(T data, String traceId) {
        return new Result<>(ErrorCode.SUCCESS.getCode(), ErrorCode.SUCCESS.getMessage(), data, traceId);
    }

    public static <T> Result<T> fail(ErrorCode errorCode, String detail, String traceId) {
        return new Result<>(errorCode.getCode(), detail != null ? detail : errorCode.getMessage(), null, traceId);
    }
}
