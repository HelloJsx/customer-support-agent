package com.support.agent.config;

import java.time.Duration;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Consistency controls for chat entry: per-conversation turn serialization and client message
 * idempotency. Lock wait/lease values are deliberately not database locks so slow model calls do
 * not hold database connections.
 */
@Data
@ConfigurationProperties(prefix = "app.chat.consistency")
public class ChatConsistencyProperties {

    /** Conversation turn lock store: {@code in-memory} (single instance) or {@code redis}. */
    private String turnLockStore = "in-memory";

    /** Maximum wait for an earlier turn on the same conversation to finish. */
    private Duration turnLockWait = Duration.ofSeconds(60);

    /** Redis turn-lock lease; must exceed the maximum streaming turn duration. */
    private Duration turnLockLease = Duration.ofSeconds(150);

    /** Maximum wait for an in-flight duplicate clientMessageId to complete before replaying. */
    private Duration idempotencyWait = Duration.ofSeconds(30);

    /** PROCESSING idempotency records older than this are considered abandoned and may be retried. */
    private Duration idempotencyProcessingTimeout = Duration.ofMinutes(5);
}
