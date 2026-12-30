package com.support.agent.repository;

import com.support.agent.model.entity.ChatIdempotencyRecord;
import com.support.agent.model.enums.ChatIdempotencyStatus;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface ChatIdempotencyRepository extends JpaRepository<ChatIdempotencyRecord, UUID> {

    Optional<ChatIdempotencyRecord> findByCustomerNoAndClientMessageId(
            String customerNo, String clientMessageId);

    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = false)
    @Query("update ChatIdempotencyRecord r set r.status = :completed, r.conversationId = :conversationId, "
            + "r.responseJson = :responseJson, r.updatedAt = :now "
            + "where r.id = :id and r.status = :processing")
    int complete(@Param("id") UUID id,
                 @Param("processing") ChatIdempotencyStatus processing,
                 @Param("completed") ChatIdempotencyStatus completed,
                 @Param("conversationId") String conversationId,
                 @Param("responseJson") String responseJson,
                 @Param("now") Instant now);

    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = false)
    @Query("delete from ChatIdempotencyRecord r "
            + "where r.id = :id and r.status = :processing")
    int deleteProcessing(@Param("id") UUID id,
                         @Param("processing") ChatIdempotencyStatus processing);

    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = false)
    @Query("delete from ChatIdempotencyRecord r "
            + "where r.id = :id and r.status = :processing and r.updatedAt <= :cutoff")
    int deleteStaleProcessing(@Param("id") UUID id,
                              @Param("processing") ChatIdempotencyStatus processing,
                              @Param("cutoff") Instant cutoff);
}
