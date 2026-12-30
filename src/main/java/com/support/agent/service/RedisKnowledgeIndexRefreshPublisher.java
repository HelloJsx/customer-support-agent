package com.support.agent.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Publishes a lightweight invalidation signal so every instance rebuilds its knowledge snapshot
 * from the database. Redis failures are logged only: the periodic reconciliation check still picks
 * up the change, and pub/sub is at-most-once by design.
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "app.events", name = "bus", havingValue = "redis")
public class RedisKnowledgeIndexRefreshPublisher implements KnowledgeIndexRefreshPublisher {

    public static final String CHANNEL = "knowledge:index:refresh";

    private final StringRedisTemplate redisTemplate;

    @Override
    public void publishRefresh() {
        try {
            redisTemplate.convertAndSend(CHANNEL, "refresh");
        } catch (Exception ex) {
            log.warn("Failed to publish knowledge index refresh signal; other instances will catch up "
                    + "via the periodic reconciliation check: {}", ex.getMessage());
        }
    }
}
