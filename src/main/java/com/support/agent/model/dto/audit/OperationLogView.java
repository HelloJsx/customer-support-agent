package com.support.agent.model.dto.audit;

import com.support.agent.model.entity.OperationLog;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.UUID;

@Schema(description = "操作审计日志")
public record OperationLogView(
        @Schema(description = "日志主键 ID") UUID id,
        @Schema(description = "记录时间（ISO-8601 UTC）") Instant createdAt,
        @Schema(description = "操作人", example = "staff-admin") String actor,
        @Schema(description = "操作人类型", example = "STAFF") String actorType,
        @Schema(description = "操作动作", example = "REFUND_DECISION") String action,
        @Schema(description = "资源类型", example = "APPROVAL") String resourceType,
        @Schema(description = "资源 ID", example = "AP20261224-654321") String resourceId,
        @Schema(description = "操作摘要") String summary,
        @Schema(description = "操作详情") String detail,
        @Schema(description = "链路追踪 ID") String traceId) {

    public static OperationLogView from(OperationLog log) {
        return new OperationLogView(
                log.getId(),
                log.getCreatedAt(),
                log.getActor(),
                log.getActorType(),
                log.getAction(),
                log.getResourceType(),
                log.getResourceId(),
                log.getSummary(),
                log.getDetail(),
                log.getTraceId());
    }
}
