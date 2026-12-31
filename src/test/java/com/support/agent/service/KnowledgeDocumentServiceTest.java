package com.support.agent.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.support.agent.config.RagProperties;
import com.support.agent.model.entity.KnowledgeDocument;
import com.support.agent.model.enums.KnowledgeDocumentStatus;
import com.support.agent.repository.KnowledgeDocumentRepository;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class KnowledgeDocumentServiceTest {

    private final KnowledgeDocumentRepository documentRepository = mock(KnowledgeDocumentRepository.class);
    private final KnowledgeService knowledgeService = mock(KnowledgeService.class);
    private final PublishedKnowledgeSourceLoader sourceLoader = mock(PublishedKnowledgeSourceLoader.class);
    private final KnowledgeIndexSyncService syncService = mock(KnowledgeIndexSyncService.class);
    private final KnowledgeIndexRefreshPublisher refreshPublisher = mock(KnowledgeIndexRefreshPublisher.class);
    private KnowledgeDocumentService service;

    @BeforeEach
    void setUp() {
        service = new KnowledgeDocumentService(documentRepository, knowledgeService, new RagProperties(),
                sourceLoader, syncService, refreshPublisher);
    }

    @AfterEach
    void clearSynchronization() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void publishRefreshesLocalIndexAndSignalsOthersOnlyAfterCommit() {
        KnowledgeDocument document = draft("doc-a");
        when(documentRepository.findByDocKey("doc-a")).thenReturn(Optional.of(document));
        when(documentRepository.saveAndFlush(document)).thenReturn(document);

        TransactionSynchronizationManager.initSynchronization();
        service.publish("doc-a");

        assertThat(document.getStatus()).isEqualTo(KnowledgeDocumentStatus.PUBLISHED);
        verifyNoInteractions(syncService, refreshPublisher);

        List<TransactionSynchronization> synchronizations =
                TransactionSynchronizationManager.getSynchronizations();
        synchronizations.forEach(TransactionSynchronization::afterCommit);

        verify(syncService).refreshFromDatabase();
        verify(refreshPublisher).publishRefresh();
    }

    @Test
    void publishSkipsIndexRefreshAndSignalWhenTransactionRollsBack() {
        KnowledgeDocument document = draft("doc-b");
        when(documentRepository.findByDocKey("doc-b")).thenReturn(Optional.of(document));
        when(documentRepository.saveAndFlush(document)).thenReturn(document);

        TransactionSynchronizationManager.initSynchronization();
        service.publish("doc-b");
        TransactionSynchronizationManager.clearSynchronization();

        verifyNoInteractions(syncService, refreshPublisher, knowledgeService);
    }

    @Test
    void seedToleratesConcurrentInsertConflicts() {
        when(documentRepository.existsByDocKey(anyString())).thenReturn(false);
        AtomicInteger saveCalls = new AtomicInteger();
        when(documentRepository.saveAndFlush(any(KnowledgeDocument.class))).thenAnswer(invocation -> {
            if (saveCalls.getAndIncrement() == 0) {
                throw new DataIntegrityViolationException("duplicate doc_key");
            }
            return invocation.getArgument(0);
        });

        int imported = service.seedFromClasspathIfMissing();

        assertThat(imported).isPositive();
        assertThat(saveCalls.get()).isEqualTo(imported + 1);
    }

    private KnowledgeDocument draft(String docKey) {
        KnowledgeDocument document = new KnowledgeDocument();
        document.setDocKey(docKey);
        document.setTitle("标题");
        document.setContentMd("# 标题\n\n内容");
        document.setStatus(KnowledgeDocumentStatus.DRAFT);
        document.setPolicyKey(docKey);
        document.setDocVersion(1);
        return document;
    }
}
