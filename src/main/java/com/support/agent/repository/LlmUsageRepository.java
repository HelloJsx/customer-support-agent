package com.support.agent.repository;

import com.support.agent.model.entity.LlmUsage;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface LlmUsageRepository extends JpaRepository<LlmUsage, UUID> {

    List<LlmUsage> findByCreatedAtGreaterThanEqualAndCreatedAtLessThanOrderByCreatedAtAsc(Instant from, Instant to);

    List<LlmUsage> findByConversationIdOrderByCreatedAtAsc(String conversationId);
}
