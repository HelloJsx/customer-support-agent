package com.support.agent.service;

import com.support.agent.model.entity.KnowledgeDocument;
import com.support.agent.model.enums.KnowledgeDocumentStatus;
import com.support.agent.repository.KnowledgeDocumentRepository;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Loads the published knowledge documents and maps them to the index source representation.
 * Shared by publish/archive refresh, startup bootstrap and cross-instance reconciliation.
 */
@Component
@RequiredArgsConstructor
public class PublishedKnowledgeSourceLoader {

    private final KnowledgeDocumentRepository documentRepository;

    @Transactional(readOnly = true)
    public List<KnowledgeService.KnowledgeSource> loadPublished() {
        return documentRepository.findByStatusOrderByDocKeyAsc(KnowledgeDocumentStatus.PUBLISHED).stream()
                .map(PublishedKnowledgeSourceLoader::toSource)
                .toList();
    }

    public static KnowledgeService.KnowledgeSource toSource(KnowledgeDocument document) {
        return new KnowledgeService.KnowledgeSource(
                document.getDocKey(), document.getTitle(), document.getContentMd(), document.getVersion(),
                document.getPolicyKey(), document.getDocVersion(), document.getEffectiveFrom(),
                document.getEffectiveTo(), document.getPriority());
    }
}
