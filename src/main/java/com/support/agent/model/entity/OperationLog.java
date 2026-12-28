package com.support.agent.model.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Durable audit record for state-changing operations performed by users, agents or internal
 * services. Agent-internal decision steps live in {@code agent_traces}; this table captures
 * business actions such as approval decisions and ticket lifecycle changes.
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "operation_logs")
public class OperationLog extends BaseEntity {

    @Column(name = "actor", nullable = false, length = 64)
    private String actor;

    @Column(name = "actor_type", nullable = false, length = 32)
    private String actorType;

    @Column(name = "action", nullable = false, length = 64)
    private String action;

    @Column(name = "resource_type", nullable = false, length = 64)
    private String resourceType;

    @Column(name = "resource_id", length = 128)
    private String resourceId;

    @Column(name = "summary", length = 512)
    private String summary;

    @Column(name = "detail", columnDefinition = "TEXT")
    private String detail;

    @Column(name = "trace_id", length = 64)
    private String traceId;
}
