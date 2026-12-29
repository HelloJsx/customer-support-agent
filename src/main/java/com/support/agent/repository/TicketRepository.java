package com.support.agent.repository;

import com.support.agent.model.entity.Ticket;
import com.support.agent.model.enums.Intent;
import com.support.agent.model.enums.TicketStatus;
import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface TicketRepository extends JpaRepository<Ticket, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from Ticket t where t.id = :id")
    Optional<Ticket> findByIdForUpdate(@Param("id") UUID id);

    Optional<Ticket> findByTicketNo(String ticketNo);

    boolean existsByTicketNo(String ticketNo);

    Optional<Ticket> findTopByConversationIdAndStatusInOrderByCreatedAtDesc(
            String conversationId, Collection<TicketStatus> statuses);

    Optional<Ticket> findTopByConversationIdOrderByCreatedAtDesc(String conversationId);

    Optional<Ticket> findTopByConversationIdAndHumanHandledTrueAndStatusInOrderByCreatedAtDesc(
            String conversationId, Collection<TicketStatus> statuses);

    List<Ticket> findByHumanHandledTrueAndStatusIn(Collection<TicketStatus> statuses);

    Optional<Ticket> findTopByConversationIdAndCustomerNoAndIntentAndStatusInOrderByCreatedAtDesc(
            String conversationId, String customerNo, Intent intent, Collection<TicketStatus> statuses);

    Optional<Ticket> findTopByConversationIdAndCustomerNoAndIntentInAndStatusInOrderByCreatedAtDesc(
            String conversationId, String customerNo, Collection<Intent> intents, Collection<TicketStatus> statuses);

    Page<Ticket> findByStatus(TicketStatus status, Pageable pageable);

    Page<Ticket> findByCustomerNo(String customerNo, Pageable pageable);

    Page<Ticket> findByCustomerNoAndStatus(String customerNo, TicketStatus status, Pageable pageable);

    long countByStatus(TicketStatus status);
}
