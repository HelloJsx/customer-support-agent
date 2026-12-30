package com.support.agent.repository;

import com.support.agent.model.entity.OutboxEvent;
import com.support.agent.model.enums.OutboxStatus;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface OutboxEventRepository extends JpaRepository<OutboxEvent, UUID> {

    Optional<OutboxEvent> findByEventTypeAndAggregateKey(String eventType, String aggregateKey);

    @Query("select e from OutboxEvent e "
            + "where e.eventType = :eventType "
            + "and ((e.status in :dueStatuses "
            + "and e.retryCount < :maxRetries "
            + "and (e.nextRetryAt is null or e.nextRetryAt <= :now)) "
            + "or (e.status = :pendingConfirmation "
            + "and (e.nextRetryAt is null or e.nextRetryAt <= :now))) "
            + "order by e.createdAt asc")
    List<OutboxEvent> findDueEvents(@Param("eventType") String eventType,
                                    @Param("dueStatuses") Collection<OutboxStatus> dueStatuses,
                                    @Param("pendingConfirmation") OutboxStatus pendingConfirmation,
                                    @Param("maxRetries") int maxRetries,
                                    @Param("now") Instant now,
                                    Pageable pageable);

    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update OutboxEvent e set e.status = :processingStatus, "
            + "e.claimVersion = e.claimVersion + 1, "
            + "e.leaseOwner = :owner, e.leaseExpiresAt = :leaseExpiresAt, e.updatedAt = :now "
            + "where e.id = :id and ("
            + "(e.status in :claimable and e.retryCount < :maxRetries "
            + "and (e.nextRetryAt is null or e.nextRetryAt <= :now)) "
            + "or (e.status = :pendingConfirmation "
            + "and (e.nextRetryAt is null or e.nextRetryAt <= :now)))")
    int claim(@Param("id") UUID id,
              @Param("processingStatus") OutboxStatus processingStatus,
              @Param("claimable") Collection<OutboxStatus> claimable,
              @Param("pendingConfirmation") OutboxStatus pendingConfirmation,
              @Param("maxRetries") int maxRetries,
              @Param("owner") String owner,
              @Param("leaseExpiresAt") Instant leaseExpiresAt,
              @Param("now") Instant now);

    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update OutboxEvent e set e.gatewayAttemptedAt = :attemptedAt, e.updatedAt = :now "
            + "where e.id = :id and e.status = :processing and e.claimVersion = :claimVersion")
    int markGatewayAttempted(@Param("id") UUID id,
                             @Param("processing") OutboxStatus processing,
                             @Param("claimVersion") long claimVersion,
                             @Param("attemptedAt") Instant attemptedAt,
                             @Param("now") Instant now);

    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update OutboxEvent e set e.status = :sent, e.lastError = null, e.nextRetryAt = null, "
            + "e.leaseOwner = null, e.leaseExpiresAt = null, e.updatedAt = :now "
            + "where e.id = :id and e.status = :processing and e.claimVersion = :claimVersion")
    int markSent(@Param("id") UUID id,
                 @Param("processing") OutboxStatus processing,
                 @Param("sent") OutboxStatus sent,
                 @Param("claimVersion") long claimVersion,
                 @Param("now") Instant now);

    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update OutboxEvent e set e.status = :failed, e.retryCount = :newRetryCount, "
            + "e.lastError = :lastError, e.nextRetryAt = :nextRetryAt, "
            + "e.leaseOwner = null, e.leaseExpiresAt = null, e.gatewayAttemptedAt = null, "
            + "e.updatedAt = :now "
            + "where e.id = :id and e.status = :processing and e.claimVersion = :claimVersion")
    int failAttempt(@Param("id") UUID id,
                    @Param("processing") OutboxStatus processing,
                    @Param("failed") OutboxStatus failed,
                    @Param("claimVersion") long claimVersion,
                    @Param("newRetryCount") int newRetryCount,
                    @Param("lastError") String lastError,
                    @Param("nextRetryAt") Instant nextRetryAt,
                    @Param("now") Instant now);

    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update OutboxEvent e set e.status = :pendingConfirmation, "
            + "e.leaseOwner = null, e.leaseExpiresAt = null, e.lastError = :lastError, "
            + "e.nextRetryAt = :nextRetryAt, e.confirmationAttempts = :attempts, e.updatedAt = :now "
            + "where e.id = :id and e.status = :processing and e.claimVersion = :claimVersion")
    int markPendingConfirmation(@Param("id") UUID id,
                                @Param("processing") OutboxStatus processing,
                                @Param("pendingConfirmation") OutboxStatus pendingConfirmation,
                                @Param("claimVersion") long claimVersion,
                                @Param("attempts") int attempts,
                                @Param("lastError") String lastError,
                                @Param("nextRetryAt") Instant nextRetryAt,
                                @Param("now") Instant now);

    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update OutboxEvent e set e.status = :manualReconciliation, "
            + "e.leaseOwner = null, e.leaseExpiresAt = null, e.lastError = :lastError, "
            + "e.nextRetryAt = null, e.updatedAt = :now "
            + "where e.id = :id and e.status = :processing and e.claimVersion = :claimVersion")
    int markManualReconciliation(@Param("id") UUID id,
                                 @Param("processing") OutboxStatus processing,
                                 @Param("manualReconciliation") OutboxStatus manualReconciliation,
                                 @Param("claimVersion") long claimVersion,
                                 @Param("lastError") String lastError,
                                 @Param("now") Instant now);

    @Query("select e from OutboxEvent e where e.status = :status and ("
            + "(e.leaseExpiresAt is not null and e.leaseExpiresAt <= :now) "
            + "or (e.leaseExpiresAt is null and e.updatedAt <= :cutoff)) "
            + "order by e.updatedAt asc")
    List<OutboxEvent> findStaleEvents(@Param("status") OutboxStatus status,
                                      @Param("now") Instant now,
                                      @Param("cutoff") Instant cutoff,
                                      Pageable pageable);

    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update OutboxEvent e set e.status = :failed, e.retryCount = :newRetryCount, "
            + "e.lastError = :lastError, e.nextRetryAt = :nextRetryAt, "
            + "e.leaseOwner = null, e.leaseExpiresAt = null, e.gatewayAttemptedAt = null, "
            + "e.claimVersion = e.claimVersion + 1, e.updatedAt = :now "
            + "where e.id = :id and e.status = :processing and e.claimVersion = :expectedClaimVersion")
    int reclaimStale(@Param("id") UUID id,
                     @Param("failed") OutboxStatus failed,
                     @Param("processing") OutboxStatus processing,
                     @Param("expectedClaimVersion") long expectedClaimVersion,
                     @Param("newRetryCount") int newRetryCount,
                     @Param("lastError") String lastError,
                     @Param("nextRetryAt") Instant nextRetryAt,
                     @Param("now") Instant now);

    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update OutboxEvent e set e.status = :pendingConfirmation, "
            + "e.leaseOwner = null, e.leaseExpiresAt = null, e.lastError = :lastError, "
            + "e.nextRetryAt = :nextRetryAt, e.claimVersion = e.claimVersion + 1, e.updatedAt = :now "
            + "where e.id = :id and e.status = :processing and e.claimVersion = :expectedClaimVersion")
    int reclaimToPendingConfirmation(@Param("id") UUID id,
                                     @Param("processing") OutboxStatus processing,
                                     @Param("pendingConfirmation") OutboxStatus pendingConfirmation,
                                     @Param("expectedClaimVersion") long expectedClaimVersion,
                                     @Param("lastError") String lastError,
                                     @Param("nextRetryAt") Instant nextRetryAt,
                                     @Param("now") Instant now);

    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update OutboxEvent e set e.status = :manualReconciliation, "
            + "e.leaseOwner = null, e.leaseExpiresAt = null, e.lastError = :lastError, "
            + "e.nextRetryAt = null, e.claimVersion = e.claimVersion + 1, e.updatedAt = :now "
            + "where e.id = :id and e.status = :processing and e.claimVersion = :expectedClaimVersion")
    int reclaimToManualReconciliation(@Param("id") UUID id,
                                      @Param("processing") OutboxStatus processing,
                                      @Param("manualReconciliation") OutboxStatus manualReconciliation,
                                      @Param("expectedClaimVersion") long expectedClaimVersion,
                                      @Param("lastError") String lastError,
                                      @Param("now") Instant now);

    @Query("select count(e) from OutboxEvent e where e.status = :status and ("
            + "(e.leaseExpiresAt is not null and e.leaseExpiresAt <= :now) "
            + "or (e.leaseExpiresAt is null and e.updatedAt <= :cutoff))")
    long countStaleProcessing(@Param("status") OutboxStatus status,
                              @Param("now") Instant now,
                              @Param("cutoff") Instant cutoff);

    @Query("select min(e.createdAt) from OutboxEvent e where e.status in :statuses")
    Instant oldestPendingCreatedAt(@Param("statuses") Collection<OutboxStatus> statuses);

    long countByStatus(OutboxStatus status);

    @Query("select count(e) from OutboxEvent e where e.status = :status and e.retryCount >= :maxRetries")
    long countRetryExhausted(@Param("status") OutboxStatus status,
                             @Param("maxRetries") int maxRetries);
}
