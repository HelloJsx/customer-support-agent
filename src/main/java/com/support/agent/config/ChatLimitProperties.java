package com.support.agent.config;

import java.time.Duration;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Admission limits applied at the chat entry (both synchronous and streaming responses). Limits
 * are keyed by the server-resolved effective customer number, so all callers acting for the same
 * customer share one bucket.
 */
@Data
@ConfigurationProperties(prefix = "app.chat.limits")
public class ChatLimitProperties {

    private boolean enabled = true;

    /** Admission counter store: {@code in-memory} (single instance) or {@code redis} (shared). */
    private String store = "in-memory";

    /** TTL for the Redis concurrency counter so crashed instances do not leak slots forever. */
    private Duration concurrencyTtl = Duration.ofMinutes(10);

    /** Maximum chat requests per customer within {@link #window}; <= 0 disables rate limiting. */
    private int maxRequestsPerWindow = 30;

    /** Sliding window used for the per-customer request rate limit. */
    private Duration window = Duration.ofMinutes(1);

    /** Maximum in-flight chat requests per customer; <= 0 disables concurrency limiting. */
    private int maxConcurrentPerCustomer = 2;
}
