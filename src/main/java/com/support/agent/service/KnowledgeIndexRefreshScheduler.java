package com.support.agent.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodic reconciliation that recovers knowledge index updates missed by the Redis Pub/Sub
 * refresh signal (instance restart during publish, Redis reconnect, transient listener failure).
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "app.events", name = "bus", havingValue = "redis")
public class KnowledgeIndexRefreshScheduler {

    private final KnowledgeIndexSyncService syncService;

    @Scheduled(
            initialDelayString = "${app.knowledge.refresh-check-interval-ms:30000}",
            fixedDelayString = "${app.knowledge.refresh-check-interval-ms:30000}")
    public void reconcile() {
        try {
            syncService.refreshIfChanged();
        } catch (Exception ex) {
            log.warn("Knowledge index reconciliation failed: {}", ex.getMessage());
        }
    }
}
