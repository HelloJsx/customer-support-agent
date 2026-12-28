package com.support.agent.repository;

import com.support.agent.model.entity.KnowledgeDocument;
import com.support.agent.model.enums.KnowledgeDocumentStatus;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface KnowledgeDocumentRepository extends JpaRepository<KnowledgeDocument, UUID> {

    Optional<KnowledgeDocument> findByDocKey(String docKey);

    boolean existsByDocKey(String docKey);

    List<KnowledgeDocument> findAllByOrderByDocKeyAsc();

    List<KnowledgeDocument> findByStatusOrderByDocKeyAsc(KnowledgeDocumentStatus status);
}
