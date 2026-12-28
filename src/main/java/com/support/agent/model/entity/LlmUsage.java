package com.support.agent.model.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.util.UUID;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "llm_usage")
public class LlmUsage extends BaseEntity {

    @Column(name = "ticket_id")
    private UUID ticketId;

    @Column(name = "conversation_id", length = 64)
    private String conversationId;

    @Column(name = "agent", nullable = false, length = 32)
    private String agent;

    @Column(name = "model", length = 128)
    private String model;

    /** Content hash of the prompt templates active when the call was made. */
    @Column(name = "prompt_version", length = 64)
    private String promptVersion;

    /** End-to-end model call latency in milliseconds. */
    @Column(name = "latency_ms", nullable = false)
    private long latencyMs;

    @Column(name = "input_tokens", nullable = false)
    private int inputTokens;

    @Column(name = "output_tokens", nullable = false)
    private int outputTokens;

    @Column(name = "total_tokens", nullable = false)
    private int totalTokens;

    @Column(name = "estimated_cost", nullable = false, precision = 14, scale = 6)
    private BigDecimal estimatedCost = BigDecimal.ZERO;
}
