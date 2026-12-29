package com.support.agent.model.dto.knowledge;

import com.support.agent.model.entity.KnowledgeDocument;
import com.support.agent.model.enums.KnowledgeDocumentStatus;
import java.time.Instant;
import java.time.LocalDate;

public record KnowledgeDocumentView(
        String docKey,
        String title,
        String contentMd,
        KnowledgeDocumentStatus status,
        int version,
        Instant publishedAt,
        Instant createdAt,
        Instant updatedAt,
        String policyKey,
        int docVersion,
        LocalDate effectiveFrom,
        LocalDate effectiveTo,
        int priority) {

    public static KnowledgeDocumentView from(KnowledgeDocument document) {
        return new KnowledgeDocumentView(
                document.getDocKey(),
                document.getTitle(),
                document.getContentMd(),
                document.getStatus(),
                document.getVersion(),
                document.getPublishedAt(),
                document.getCreatedAt(),
                document.getUpdatedAt(),
                document.getPolicyKey(),
                document.getDocVersion(),
                document.getEffectiveFrom(),
                document.getEffectiveTo(),
                document.getPriority());
    }
}
