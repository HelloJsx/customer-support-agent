package com.support.agent.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.support.agent.model.entity.KnowledgeIndexState;
import com.support.agent.model.enums.KnowledgeDocumentStatus;
import com.support.agent.repository.KnowledgeDocumentRepository;
import com.support.agent.repository.KnowledgeIndexStateRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class KnowledgeIndexSyncServiceTest {

    private final PublishedKnowledgeSourceLoader sourceLoader = mock(PublishedKnowledgeSourceLoader.class);
    private final KnowledgeDocumentRepository documentRepository = mock(KnowledgeDocumentRepository.class);
    private final KnowledgeIndexStateRepository indexStateRepository = mock(KnowledgeIndexStateRepository.class);
    private final KnowledgeService knowledgeService = mock(KnowledgeService.class);
    private KnowledgeIndexSyncService syncService;

    @BeforeEach
    void setUp() {
        when(documentRepository.findFingerprintRows(KnowledgeDocumentStatus.PUBLISHED))
                .thenReturn(rows("faq.md", 1));
        when(indexStateRepository.findById("active")).thenReturn(Optional.of(state("batch-1")));
        syncService = new KnowledgeIndexSyncService(sourceLoader, documentRepository, indexStateRepository,
                knowledgeService);
    }

    @Test
    void refreshFromDatabaseReloadsSnapshotAndRecordsFingerprint() {
        List<KnowledgeService.KnowledgeSource> sources = List.of();
        when(sourceLoader.loadPublished()).thenReturn(sources);

        syncService.refreshFromDatabase();

        verify(knowledgeService).refreshDocuments(sources);
        verify(knowledgeService).reloadActiveBatch();

        assertThat(syncService.refreshIfChanged()).isFalse();
        verify(knowledgeService, times(1)).refreshDocuments(sources);
        verify(knowledgeService, times(1)).reloadActiveBatch();
    }

    @Test
    void refreshIfChangedReloadsWhenPublishedDocumentsChange() {
        when(sourceLoader.loadPublished()).thenReturn(List.of());
        syncService.refreshFromDatabase();
        when(documentRepository.findFingerprintRows(KnowledgeDocumentStatus.PUBLISHED))
                .thenReturn(rows("faq.md", 2));

        assertThat(syncService.refreshIfChanged()).isTrue();

        verify(knowledgeService, times(2)).refreshDocuments(List.of());
        verify(knowledgeService, times(2)).reloadActiveBatch();
    }

    @Test
    void refreshIfChangedReloadsWhenActiveVectorBatchChanges() {
        when(sourceLoader.loadPublished()).thenReturn(List.of());
        syncService.refreshFromDatabase();
        when(indexStateRepository.findById("active")).thenReturn(Optional.of(state("batch-2")));

        assertThat(syncService.refreshIfChanged()).isTrue();

        verify(knowledgeService, times(2)).reloadActiveBatch();
    }

    @Test
    void refreshIfChangedReloadsWhenPublishedDocumentsAppear() {
        when(documentRepository.findFingerprintRows(KnowledgeDocumentStatus.PUBLISHED))
                .thenReturn(List.of());
        when(indexStateRepository.findById("active")).thenReturn(Optional.empty());
        syncService.refreshFromDatabase();
        verify(knowledgeService, never()).refreshDocuments(null);

        when(documentRepository.findFingerprintRows(KnowledgeDocumentStatus.PUBLISHED))
                .thenReturn(rows("faq.md", 0));

        assertThat(syncService.refreshIfChanged()).isTrue();
        verify(knowledgeService, times(2)).refreshDocuments(List.of());
    }

    private List<Object[]> rows(String docKey, int version) {
        List<Object[]> rows = new ArrayList<>();
        rows.add(new Object[]{docKey, version});
        return rows;
    }

    private KnowledgeIndexState state(String activeBatch) {
        KnowledgeIndexState state = new KnowledgeIndexState();
        state.setId("active");
        state.setActiveBatch(activeBatch);
        return state;
    }
}
