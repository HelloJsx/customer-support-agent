package com.support.agent.repository;

import com.support.agent.model.entity.LlmUsage;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface LlmUsageRepository extends JpaRepository<LlmUsage, UUID> {

    List<LlmUsage> findByCreatedAtGreaterThanEqualAndCreatedAtLessThanOrderByCreatedAtAsc(Instant from, Instant to);

    List<LlmUsage> findByConversationIdOrderByCreatedAtAsc(String conversationId);

    @Query("select count(u), sum(u.inputTokens), sum(u.outputTokens), sum(u.totalTokens), sum(u.estimatedCost) "
            + "from LlmUsage u where u.createdAt >= :from and u.createdAt < :to")
    List<Object[]> aggregateTotals(@Param("from") Instant from, @Param("to") Instant to);

    @Query("select u.agent, count(u), sum(u.inputTokens), sum(u.outputTokens), sum(u.totalTokens), "
            + "sum(u.estimatedCost) from LlmUsage u "
            + "where u.createdAt >= :from and u.createdAt < :to "
            + "group by u.agent order by u.agent")
    List<Object[]> aggregateByAgent(@Param("from") Instant from, @Param("to") Instant to);

    @Query("select u.model, count(u), sum(u.inputTokens), sum(u.outputTokens), sum(u.totalTokens), "
            + "sum(u.estimatedCost) from LlmUsage u "
            + "where u.createdAt >= :from and u.createdAt < :to "
            + "group by u.model order by u.model")
    List<Object[]> aggregateByModel(@Param("from") Instant from, @Param("to") Instant to);
}
