package com.support.agent.config;

import java.time.Duration;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "app.refund")
public class RefundProperties {

    /** Gateway implementation selector; {@code mock} is the built-in local adapter. */
    private String gateway = "mock";

    private Outbox outbox = new Outbox();

    @Data
    public static class Outbox {

        private boolean enabled = true;

        private long pollIntervalMs = 2000;

        private int maxRetries = 5;

        private Duration retryBackoff = Duration.ofSeconds(30);

        private int batchSize = 20;
    }
}
