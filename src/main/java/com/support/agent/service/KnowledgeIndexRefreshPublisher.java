package com.support.agent.service;

/**
 * Cross-instance invalidation signal for the in-memory knowledge index (BM25 snapshot and active
 * vector batch). Implementations may broadcast the signal to other instances; the receiving side
 * reloads from the database, which stays the source of truth.
 */
@FunctionalInterface
public interface KnowledgeIndexRefreshPublisher {

    void publishRefresh();
}
