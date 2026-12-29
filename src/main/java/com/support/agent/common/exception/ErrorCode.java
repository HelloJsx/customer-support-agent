package com.support.agent.common.exception;

import org.springframework.http.HttpStatus;

public enum ErrorCode {

    BAD_REQUEST(40000, HttpStatus.BAD_REQUEST, "请求参数不合法"),
    VALIDATION_ERROR(40001, HttpStatus.BAD_REQUEST, "参数校验失败"),
    UNAUTHENTICATED(40100, HttpStatus.UNAUTHORIZED, "未认证或凭证无效"),
    FORBIDDEN(40300, HttpStatus.FORBIDDEN, "无权访问该资源"),
    NOT_FOUND(40400, HttpStatus.NOT_FOUND, "资源不存在"),
    INVALID_STATE(40900, HttpStatus.CONFLICT, "当前状态不允许该操作"),
    APPROVAL_REQUIRED(40901, HttpStatus.CONFLICT, "该操作需要人工审批"),
    CHAT_RATE_LIMITED(42900, HttpStatus.TOO_MANY_REQUESTS, "对话请求过于频繁，请稍后再试"),
    CHAT_CONCURRENCY_LIMITED(42901, HttpStatus.TOO_MANY_REQUESTS, "当前客户对话并发数已达上限，请稍后再试"),
    AI_UNAVAILABLE(50300, HttpStatus.SERVICE_UNAVAILABLE, "AI 服务暂不可用"),
    AUTH_UNAVAILABLE(50301, HttpStatus.SERVICE_UNAVAILABLE, "认证服务暂不可用"),
    INTERNAL_ERROR(50000, HttpStatus.INTERNAL_SERVER_ERROR, "系统内部错误");

    private final int code;
    private final HttpStatus httpStatus;
    private final String defaultMessage;

    ErrorCode(int code, HttpStatus httpStatus, String defaultMessage) {
        this.code = code;
        this.httpStatus = httpStatus;
        this.defaultMessage = defaultMessage;
    }

    public int code() {
        return code;
    }

    public HttpStatus httpStatus() {
        return httpStatus;
    }

    public String defaultMessage() {
        return defaultMessage;
    }
}
