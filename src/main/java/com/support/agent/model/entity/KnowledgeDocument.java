package com.support.agent.model.entity;

import com.support.agent.model.enums.KnowledgeDocumentStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.time.LocalDate;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "knowledge_documents")
public class KnowledgeDocument extends BaseEntity {

    @Column(name = "doc_key", nullable = false, length = 128)
    private String docKey;

    @Column(name = "title", nullable = false, length = 255)
    private String title;

    @Column(name = "content_md", nullable = false, columnDefinition = "TEXT")
    private String contentMd;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private KnowledgeDocumentStatus status = KnowledgeDocumentStatus.DRAFT;

    @Version
    @Column(name = "version", nullable = false)
    private int version;

    @Column(name = "published_at")
    private Instant publishedAt;

    @Column(name = "policy_key", nullable = false, length = 128)
    private String policyKey;

    @Column(name = "doc_version", nullable = false)
    private int docVersion = 1;

    @Column(name = "effective_from")
    private LocalDate effectiveFrom;

    @Column(name = "effective_to")
    private LocalDate effectiveTo;

    @Column(name = "priority", nullable = false)
    private int priority = 0;
}
