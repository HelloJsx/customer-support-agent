package com.support.agent.repository;

import com.support.agent.model.entity.AgentTrace;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AgentTraceRepository extends JpaRepository<AgentTrace, UUID> {

    List<AgentTrace> findByTicketIdOrderByStepNoAsc(UUID ticketId);

    List<AgentTrace> findByTicketIdOrderByTurnNoAscStepNoAsc(UUID ticketId);

    List<AgentTrace> findByConversationIdOrderByTurnNoAscStepNoAsc(String conversationId);

    @Query("select coalesce(max(t.stepNo), 0) from AgentTrace t where t.ticketId = :ticketId")
    int maxStepNo(@Param("ticketId") UUID ticketId);

    @Query("select coalesce(max(t.turnNo), 0) from AgentTrace t where t.ticketId = :ticketId")
    int maxTurnNo(@Param("ticketId") UUID ticketId);
}
