package com.support.agent.service;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Single-instance mode: the local instance already refreshed its index from the database, so no
 * cross-instance signal is needed.
 */
@Component
@ConditionalOnProperty(prefix = "app.events", name = "bus", havingValue = "in-memory", matchIfMissing = true)
public class InMemoryKnowledgeIndexRefreshPublisher implements KnowledgeIndexRefreshPublisher {

    @Override
    public void publishRefresh() {
    }
}
