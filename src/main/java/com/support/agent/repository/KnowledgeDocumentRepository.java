package com.support.agent.repository;

import com.support.agent.model.entity.KnowledgeDocument;
import com.support.agent.model.enums.KnowledgeDocumentStatus;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface KnowledgeDocumentRepository extends JpaRepository<KnowledgeDocument, UUID> {

    Optional<KnowledgeDocument> findByDocKey(String docKey);

    boolean existsByDocKey(String docKey);

    List<KnowledgeDocument> findAllByOrderByDocKeyAsc();

    List<KnowledgeDocument> findByStatusOrderByDocKeyAsc(KnowledgeDocumentStatus status);

    /** Lightweight projection used for the cross-instance index freshness fingerprint. */
    @Query("select d.docKey, d.version from KnowledgeDocument d where d.status = :status order by d.docKey asc")
    List<Object[]> findFingerprintRows(@Param("status") KnowledgeDocumentStatus status);
}
