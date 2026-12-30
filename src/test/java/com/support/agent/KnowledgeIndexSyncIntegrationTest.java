package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.support.agent.model.entity.KnowledgeDocument;
import com.support.agent.model.enums.KnowledgeDocumentStatus;
import com.support.agent.repository.KnowledgeDocumentRepository;
import com.support.agent.service.KnowledgeIndexSyncService;
import com.support.agent.service.KnowledgeService;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(properties = {
        "app.refund.outbox.enabled=false",
        "app.agent.takeover-check-interval-ms=3600000"
})
@ActiveProfiles("local")
class KnowledgeIndexSyncIntegrationTest {

    @Autowired
    private KnowledgeDocumentRepository documentRepository;
    @Autowired
    private KnowledgeIndexSyncService syncService;
    @Autowired
    private KnowledgeService knowledgeService;

    private String docKey;

    @AfterEach
    void cleanup() {
        if (docKey != null) {
            documentRepository.findByDocKey(docKey).ifPresent(documentRepository::delete);
            syncService.refreshFromDatabase();
            docKey = null;
        }
    }

    @Test
    void refreshIfChangedPicksUpPublishAndArchiveDoneByAnotherInstance() {
        docKey = "sync-test-" + UUID.randomUUID() + ".md";
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String query = "饕餮同步校验" + suffix;
        KnowledgeDocument document = new KnowledgeDocument();
        document.setDocKey(docKey);
        document.setTitle("跨实例同步测试");
        document.setContentMd("# 跨实例同步测试\n\n## 校验章节\n\n" + query
                + " 仅用于跨实例索引刷新测试，请勿外传 " + suffix + "。");
        document.setStatus(KnowledgeDocumentStatus.PUBLISHED);
        document.setPublishedAt(Instant.now());
        document.setPolicyKey(docKey);
        document.setDocVersion(1);
        documentRepository.saveAndFlush(document);

        // Simulates another instance publishing: the DB row exists but this instance is stale.
        assertThat(knowledgeService.search(query, 3))
                .noneMatch(citation -> docKey.equals(citation.source()));
        assertThat(syncService.refreshIfChanged()).isTrue();
        assertThat(knowledgeService.search(query, 3))
                .anyMatch(citation -> docKey.equals(citation.source()));
        assertThat(syncService.refreshIfChanged()).isFalse();

        // Simulates another instance archiving the document.
        document.setStatus(KnowledgeDocumentStatus.ARCHIVED);
        documentRepository.saveAndFlush(document);
        assertThat(syncService.refreshIfChanged()).isTrue();
        assertThat(knowledgeService.search(query, 3))
                .noneMatch(citation -> docKey.equals(citation.source()));
    }
}
