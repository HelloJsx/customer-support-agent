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
            + "and e.status in :statuses "
            + "and e.retryCount < :maxRetries "
            + "and (e.nextRetryAt is null or e.nextRetryAt <= :now) "
            + "order by e.createdAt asc")
    List<OutboxEvent> findDueEvents(@Param("eventType") String eventType,
                                    @Param("statuses") Collection<OutboxStatus> statuses,
                                    @Param("now") Instant now,
                                    @Param("maxRetries") int maxRetries,
                                    Pageable pageable);

    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update OutboxEvent e set e.status = :processingStatus, e.updatedAt = :now "
            + "where e.id = :id and e.status in :claimable")
    int claim(@Param("id") UUID id,
              @Param("processingStatus") OutboxStatus processingStatus,
              @Param("claimable") Collection<OutboxStatus> claimable,
              @Param("now") Instant now);

    @Query("select e from OutboxEvent e "
            + "where e.status = :status and e.updatedAt <= :cutoff "
            + "order by e.updatedAt asc")
    List<OutboxEvent> findStaleEvents(@Param("status") OutboxStatus status,
                                      @Param("cutoff") Instant cutoff,
                                      Pageable pageable);

    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update OutboxEvent e set e.status = :failed, e.retryCount = :newRetryCount, "
            + "e.lastError = :lastError, e.nextRetryAt = :nextRetryAt, e.updatedAt = :now "
            + "where e.id = :id and e.status = :processing and e.retryCount = :expectedRetryCount")
    int reclaimStale(@Param("id") UUID id,
                     @Param("failed") OutboxStatus failed,
                     @Param("processing") OutboxStatus processing,
                     @Param("expectedRetryCount") int expectedRetryCount,
                     @Param("newRetryCount") int newRetryCount,
                     @Param("lastError") String lastError,
                     @Param("nextRetryAt") Instant nextRetryAt,
                     @Param("now") Instant now);
}
