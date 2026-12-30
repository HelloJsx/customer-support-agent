package com.support.agent.common.api;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import org.slf4j.MDC;

/**
 * Uniform response envelope returned by every REST endpoint.
 */
@Schema(description = "统一响应包裹")
public record ApiResponse<T>(
        @Schema(description = "业务码，0 表示成功", example = "0") int code,
        @Schema(description = "提示信息，成功时为 ok 或 created", example = "ok") String message,
        @Schema(description = "业务数据") T data,
        @Schema(description = "链路追踪 ID") String traceId,
        @Schema(description = "响应时间（ISO-8601 UTC）", example = "2026-12-24T08:00:00Z") Instant timestamp) {

    public static <T> ApiResponse<T> ok(T data) {
        return new ApiResponse<>(0, "ok", data, currentTraceId(), Instant.now());
    }

    public static <T> ApiResponse<T> created(T data) {
        return new ApiResponse<>(0, "created", data, currentTraceId(), Instant.now());
    }

    public static ApiResponse<Void> error(int code, String message) {
        return new ApiResponse<>(code, message, null, currentTraceId(), Instant.now());
    }

    private static String currentTraceId() {
        return MDC.get("traceId");
    }
}
