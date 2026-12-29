package com.support.agent.service;

import com.support.agent.common.exception.BusinessException;
import com.support.agent.config.RagProperties;
import com.support.agent.model.dto.chat.Citation;
import com.support.agent.model.dto.knowledge.CreateKnowledgeDocumentRequest;
import com.support.agent.model.dto.knowledge.KnowledgeDocumentView;
import com.support.agent.model.dto.knowledge.KnowledgeSearchRequest;
import com.support.agent.model.dto.knowledge.UpdateKnowledgeDocumentRequest;
import com.support.agent.model.entity.KnowledgeDocument;
import com.support.agent.model.enums.KnowledgeDocumentStatus;
import com.support.agent.repository.KnowledgeDocumentRepository;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

/**
 * Knowledge base operations: draft creation, editing, publishing, archiving and search preview.
 * The retrieval index is rebuilt from the published documents immediately after publish/archive so
 * changes take effect without restarting the application.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeDocumentService {

    private final KnowledgeDocumentRepository documentRepository;
    private final KnowledgeService knowledgeService;
    private final RagProperties ragProperties;

    @Transactional(readOnly = true)
    public List<KnowledgeDocumentView> list(KnowledgeDocumentStatus status) {
        List<KnowledgeDocument> documents = status == null
                ? documentRepository.findAllByOrderByDocKeyAsc()
                : documentRepository.findByStatusOrderByDocKeyAsc(status);
        return documents.stream().map(KnowledgeDocumentView::from).toList();
    }

    @Transactional(readOnly = true)
    public KnowledgeDocumentView get(String docKey) {
        return KnowledgeDocumentView.from(require(docKey));
    }

    @Transactional
    public KnowledgeDocumentView create(CreateKnowledgeDocumentRequest request) {
        if (documentRepository.existsByDocKey(request.docKey())) {
            throw BusinessException.badRequest("知识文档已存在: " + request.docKey());
        }
        KnowledgeMarkdown.Metadata metadata = parseOrBadRequest(request.docKey(), request.contentMd());
        KnowledgeDocument document = new KnowledgeDocument();
        document.setDocKey(request.docKey());
        document.setTitle(request.title());
        document.setContentMd(request.contentMd());
        document.setStatus(KnowledgeDocumentStatus.DRAFT);
        applyMetadata(document, metadata);
        return KnowledgeDocumentView.from(documentRepository.saveAndFlush(document));
    }

    @Transactional
    public KnowledgeDocumentView update(String docKey, UpdateKnowledgeDocumentRequest request) {
        KnowledgeDocument document = require(docKey);
        if (document.getStatus() == KnowledgeDocumentStatus.PUBLISHED) {
            throw BusinessException.invalidState("已发布文档不可直接编辑，请先下架归档: " + docKey);
        }
        KnowledgeMarkdown.Metadata metadata = parseOrBadRequest(docKey, request.contentMd());
        document.setTitle(request.title());
        document.setContentMd(request.contentMd());
        applyMetadata(document, metadata);
        if (document.getStatus() == KnowledgeDocumentStatus.ARCHIVED) {
            document.setStatus(KnowledgeDocumentStatus.DRAFT);
            document.setPublishedAt(null);
        }
        return KnowledgeDocumentView.from(documentRepository.saveAndFlush(document));
    }

    @Transactional
    public KnowledgeDocumentView publish(String docKey) {
        KnowledgeDocument document = require(docKey);
        if (document.getStatus() == KnowledgeDocumentStatus.PUBLISHED) {
            return KnowledgeDocumentView.from(document);
        }
        document.setStatus(KnowledgeDocumentStatus.PUBLISHED);
        document.setPublishedAt(Instant.now());
        KnowledgeDocument saved = documentRepository.saveAndFlush(document);
        refreshPublishedIndex();
        scheduleVectorRefresh();
        return KnowledgeDocumentView.from(saved);
    }

    @Transactional
    public KnowledgeDocumentView archive(String docKey) {
        KnowledgeDocument document = require(docKey);
        if (document.getStatus() != KnowledgeDocumentStatus.PUBLISHED) {
            throw BusinessException.invalidState("仅已发布文档可下架归档: " + docKey);
        }
        document.setStatus(KnowledgeDocumentStatus.ARCHIVED);
        KnowledgeDocument saved = documentRepository.saveAndFlush(document);
        refreshPublishedIndex();
        scheduleVectorRefresh();
        return KnowledgeDocumentView.from(saved);
    }

    @Transactional(readOnly = true)
    public List<Citation> preview(String docKey, KnowledgeSearchRequest request) {
        KnowledgeDocument document = require(docKey);
        List<KnowledgeService.KnowledgeSource> sources = new ArrayList<>(publishedSources());
        sources.removeIf(source -> source.docKey().equals(document.getDocKey()));
        sources.add(toSource(document));
        return knowledgeService.searchDocuments(sources, request.query(), request.topK());
    }

    @Transactional
    public int seedFromClasspathIfMissing() {
        List<ClasspathKnowledgeDocuments.Seed> seeds;
        try {
            seeds = ClasspathKnowledgeDocuments.load(ragProperties.getKnowledgePath());
        } catch (IOException ex) {
            log.warn("Failed to load classpath knowledge seeds: {}", ex.getMessage());
            return 0;
        }
        int imported = 0;
        for (ClasspathKnowledgeDocuments.Seed seed : seeds) {
            if (documentRepository.existsByDocKey(seed.docKey())) {
                continue;
            }
            KnowledgeDocument document = new KnowledgeDocument();
            document.setDocKey(seed.docKey());
            document.setTitle(seed.title());
            document.setContentMd(seed.contentMd());
            document.setStatus(KnowledgeDocumentStatus.PUBLISHED);
            document.setPublishedAt(Instant.now());
            applyMetadata(document, seed.metadata());
            documentRepository.saveAndFlush(document);
            imported++;
        }
        return imported;
    }

    @Transactional(readOnly = true)
    public void refreshIndexFromPublished() {
        knowledgeService.refreshDocuments(publishedSources());
    }

    private void refreshPublishedIndex() {
        knowledgeService.refreshDocuments(publishedSources());
    }

    private void scheduleVectorRefresh() {
        if (!knowledgeService.isVectorSearchAvailable()) {
            return;
        }
        Thread.ofVirtual().name("knowledge-vector-reindex").start(() -> {
            try {
                knowledgeService.reindex();
            } catch (Exception ex) {
                log.warn("Async knowledge vector reindex failed after document change: {}", ex.getMessage());
            }
        });
    }

    private List<KnowledgeService.KnowledgeSource> publishedSources() {
        return documentRepository.findByStatusOrderByDocKeyAsc(KnowledgeDocumentStatus.PUBLISHED).stream()
                .map(this::toSource)
                .toList();
    }

    private KnowledgeService.KnowledgeSource toSource(KnowledgeDocument document) {
        return new KnowledgeService.KnowledgeSource(
                document.getDocKey(), document.getTitle(), document.getContentMd(), document.getVersion(),
                document.getPolicyKey(), document.getDocVersion(), document.getEffectiveFrom(),
                document.getEffectiveTo(), document.getPriority());
    }

    private KnowledgeMarkdown.Metadata parseOrBadRequest(String docKey, String contentMd) {
        try {
            return KnowledgeMarkdown.parse(docKey, contentMd).metadata();
        } catch (IllegalArgumentException ex) {
            throw BusinessException.badRequest(ex.getMessage());
        }
    }

    private void applyMetadata(KnowledgeDocument document, KnowledgeMarkdown.Metadata metadata) {
        document.setPolicyKey(metadata.policyKey());
        document.setDocVersion(metadata.version());
        document.setEffectiveFrom(metadata.effectiveFrom());
        document.setEffectiveTo(metadata.effectiveTo());
        document.setPriority(metadata.priority());
    }

    private KnowledgeDocument require(String docKey) {
        if (!StringUtils.hasText(docKey)) {
            throw BusinessException.badRequest("docKey 不能为空");
        }
        return documentRepository.findByDocKey(docKey)
                .orElseThrow(() -> BusinessException.notFound("知识文档不存在: " + docKey));
    }
}
