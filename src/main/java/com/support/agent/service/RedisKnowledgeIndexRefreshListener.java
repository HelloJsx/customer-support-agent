package com.support.agent.service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Component;

/**
 * Listens for {@link RedisKnowledgeIndexRefreshPublisher#CHANNEL} signals from other instances and
 * rebuilds the local knowledge snapshot when the database fingerprint changed. Delivery is
 * best-effort; missed signals are recovered by {@link KnowledgeIndexRefreshScheduler}.
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "app.events", name = "bus", havingValue = "redis")
public class RedisKnowledgeIndexRefreshListener {

    private final RedisConnectionFactory connectionFactory;
    private final KnowledgeIndexSyncService syncService;
    private RedisMessageListenerContainer container;

    @Autowired
    public RedisKnowledgeIndexRefreshListener(RedisConnectionFactory connectionFactory,
                                              KnowledgeIndexSyncService syncService) {
        this.connectionFactory = connectionFactory;
        this.syncService = syncService;
    }

    @PostConstruct
    void start() {
        container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener((message, pattern) -> onMessage(message),
                new ChannelTopic(RedisKnowledgeIndexRefreshPublisher.CHANNEL));
        try {
            container.afterPropertiesSet();
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to initialize Redis knowledge index refresh listener", ex);
        }
        container.start();
    }

    @PreDestroy
    void stop() {
        if (container != null) {
            try {
                container.destroy();
            } catch (Exception ex) {
                log.debug("Failed to stop Redis knowledge index refresh listener: {}", ex.getMessage());
            }
        }
    }

    void onMessage(Message message) {
        try {
            syncService.refreshIfChanged();
        } catch (Exception ex) {
            log.warn("Knowledge index refresh from Redis signal failed: {}", ex.getMessage());
        }
    }
}
