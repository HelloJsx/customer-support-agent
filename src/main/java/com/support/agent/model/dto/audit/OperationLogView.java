package com.support.agent.model.dto.audit;

import com.support.agent.model.entity.OperationLog;
import java.time.Instant;
import java.util.UUID;

public record OperationLogView(
        UUID id,
        Instant createdAt,
        String actor,
        String actorType,
        String action,
        String resourceType,
        String resourceId,
        String summary,
        String detail,
        String traceId) {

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
