package com.support.agent.repository;

import com.support.agent.model.entity.Conversation;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ConversationRepository extends JpaRepository<Conversation, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from Conversation c where c.id = :id")
    Optional<Conversation> findByIdForUpdate(@Param("id") String id);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update Conversation c set c.turnSeq = c.turnSeq + 1 where c.id = :id")
    int incrementTurnSeq(@Param("id") String id);

    @Query("select c.turnSeq from Conversation c where c.id = :id")
    long findTurnSeqById(@Param("id") String id);
}
