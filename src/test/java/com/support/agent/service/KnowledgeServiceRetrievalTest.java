package com.support.agent.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.support.agent.common.exception.BusinessException;
import com.support.agent.config.RagProperties;
import com.support.agent.model.dto.chat.Citation;
import com.support.agent.model.dto.knowledge.ReindexResult;
import com.support.agent.model.entity.KnowledgeIndexState;
import com.support.agent.repository.KnowledgeIndexStateRepository;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingSearchResult;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.filter.Filter;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.beans.factory.ObjectProvider;

@SuppressWarnings("unchecked")
class KnowledgeServiceRetrievalTest {

    @Test
    void retrievesMultipleRelevantSectionsFromSameDocumentWithHeadingMetadata() throws Exception {
        KnowledgeService service = newService(new RagProperties(), null, null);

        List<Citation> citations = service.search("退款流程是什么？退款多久到账？", 4);

        assertThat(citations).isNotEmpty();
        List<Citation> refundCitations = citations.stream()
                .filter(citation -> "refund-policy.md".equals(citation.source()))
                .toList();
        assertThat(refundCitations).hasSizeGreaterThanOrEqualTo(2);
        assertThat(refundCitations).extracting(Citation::headingPath).doesNotHaveDuplicates();
        assertThat(refundCitations).extracting(Citation::chunkIndex).doesNotHaveDuplicates();
        assertThat(refundCitations).anyMatch(citation -> citation.headingPath().contains("退款流程"));
        assertThat(refundCitations).anyMatch(citation -> citation.headingPath().contains("退款到账时间"));
        assertThat(citations).allSatisfy(citation -> {
            assertThat(citation.headingPath()).contains(" > ");
            assertThat(citation.chunkIndex()).isGreaterThanOrEqualTo(0);
        });
    }

    @Test
    void capsChunksPerDocumentAtConfiguredMaximum() throws Exception {
        RagProperties properties = new RagProperties();
        properties.setTopK(5);
        properties.setMaxChunksPerDocument(1);
        KnowledgeService service = newService(properties, null, null);

        List<Citation> citations = service.search("退款流程是什么？退款多久到账？退款资格是什么？", 5);

        assertThat(citations).isNotEmpty();
        assertThat(citations.stream().filter(citation -> "refund-policy.md".equals(citation.source())).count())
                .isEqualTo(1);
    }

    @Test
    void rejectsMatchesBelowAbsoluteKeywordThreshold() throws Exception {
        RagProperties properties = new RagProperties();
        properties.setKeywordMinScore(1000.0);
        KnowledgeService service = newService(properties, null, null);

        assertThat(service.search("退款多久到账", 4)).isEmpty();
    }

    @Test
    void weakQueryWithOnlyOrderNumberAndUnknownWordsReturnsNoCitations() throws Exception {
        KnowledgeService service = newService(new RagProperties(), null, null);

        assertThat(service.search("ORD-2026001 到哪了？颜色是什么？", 4)).isEmpty();
    }

    @Test
    void hybridSearchFusesVectorAndKeywordCandidatesWithRrfAndDeduplicates() throws Exception {
        RagProperties properties = new RagProperties();
        properties.setVectorStore("pgvector");
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        when(embeddingModel.embed(anyString()))
                .thenReturn(Response.from(Embedding.from(new float[]{0.1f, 0.2f})));
        EmbeddingStore<TextSegment> embeddingStore = mock(EmbeddingStore.class);
        TextSegment refundSegment = TextSegment.from(
                "审批通过后，微信和支付宝原路退回一般 1 到 3 个工作日到账。",
                new Metadata()
                        .put("source", "refund-policy.md")
                        .put("title", "退款与退货政策")
                        .put("headingPath", "退款与退货政策 > 退款到账时间")
                        .put("chunkIndex", 2));
        TextSegment shippingSegment = TextSegment.from(
                "现货商品在付款后 24 小时内发货，预售商品以详情页标注时间为准。",
                new Metadata()
                        .put("source", "shipping-policy.md")
                        .put("title", "配送与物流政策")
                        .put("headingPath", "配送与物流政策 > 发货时效")
                        .put("chunkIndex", 0));
        when(embeddingStore.search(any(EmbeddingSearchRequest.class))).thenReturn(
                new EmbeddingSearchResult<>(List.of(
                        new EmbeddingMatch<>(0.93, "id-1", Embedding.from(new float[]{0.1f}), refundSegment),
                        new EmbeddingMatch<>(0.88, "id-2", Embedding.from(new float[]{0.2f}), shippingSegment))));
        KnowledgeService service = newService(properties, embeddingModel, embeddingStore);

        List<Citation> citations = service.search("退款多久到账", 4);

        assertThat(citations).extracting(Citation::source)
                .contains("refund-policy.md", "shipping-policy.md");
        long duplicatedRefundChunk = citations.stream()
                .filter(citation -> "refund-policy.md".equals(citation.source()))
                .filter(citation -> citation.headingPath().contains("退款到账时间"))
                .count();
        assertThat(duplicatedRefundChunk).isEqualTo(1);
        assertThat(citations.get(0).source()).isEqualTo("refund-policy.md");
        assertThat(citations.get(0).headingPath()).contains("退款到账时间");
    }

    @Test
    void vectorSearchFailureFallsBackToKeywordSearch() throws Exception {
        RagProperties properties = new RagProperties();
        properties.setVectorStore("pgvector");
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        when(embeddingModel.embed(anyString())).thenThrow(new RuntimeException("embedding down"));
        EmbeddingStore<TextSegment> embeddingStore = mock(EmbeddingStore.class);
        KnowledgeService service = newService(properties, embeddingModel, embeddingStore);

        List<Citation> citations = service.search("退款多久到账", 4);

        assertThat(citations).isNotEmpty();
        assertThat(citations).anyMatch(citation ->
                "refund-policy.md".equals(citation.source())
                        && citation.headingPath().contains("退款到账时间"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void reindexStoresHeadingPathAndChunkIndexMetadataForEveryChunk() throws Exception {
        RagProperties properties = new RagProperties();
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        when(embeddingModel.embedAll(anyList())).thenAnswer(invocation -> {
            List<TextSegment> segments = invocation.getArgument(0);
            return Response.from(segments.stream()
                    .map(segment -> Embedding.from(new float[]{0.1f}))
                    .toList());
        });
        EmbeddingStore<TextSegment> embeddingStore = mock(EmbeddingStore.class);
        KnowledgeService service = newService(properties, embeddingModel, embeddingStore);

        ReindexResult result = service.reindex();

        assertThat(result.documents()).isGreaterThanOrEqualTo(4);
        ArgumentCaptor<List<TextSegment>> segmentsCaptor = ArgumentCaptor.forClass(List.class);
        verify(embeddingStore).addAll(anyList(), segmentsCaptor.capture());
        List<TextSegment> segments = segmentsCaptor.getValue();
        assertThat(result.segments()).isEqualTo(segments.size());
        assertThat(segments).anySatisfy(segment -> {
            Metadata metadata = segment.metadata();
            assertThat(metadata.getString("source")).isEqualTo("refund-policy.md");
            assertThat(metadata.getString("headingPath")).isEqualTo("退款与退货政策 > 退款到账时间");
            assertThat(metadata.getInteger("chunkIndex")).isEqualTo(2);
        });
        assertThat(segments.stream()
                .filter(segment -> "refund-policy.md".equals(segment.metadata().getString("source"))))
                .hasSize(5);
    }

    @Test
    void refreshDocumentsReplacesSearchIndexImmediately() throws Exception {
        KnowledgeService service = newService(new RagProperties(), null, null);
        String docKey = "temp-policy.md";
        String content = "# 临时政策\n\n## 饕餮测试章节\n\n"
                + "饕餮量子校验编号为 TQ-8899，饕餮量子校验仅限测试文档使用，饕餮量子校验请勿外传。";
        assertThat(service.search("饕餮量子校验编号", 4)).isEmpty();

        service.refreshDocuments(List.of(
                new KnowledgeService.KnowledgeSource(docKey, "临时政策", content, 1)));

        List<Citation> citations = service.search("饕餮量子校验编号", 4);
        assertThat(citations).anyMatch(citation -> docKey.equals(citation.source())
                && citation.headingPath().contains("饕餮测试章节"));

        service.refreshDocuments(List.of());
        assertThat(service.search("饕餮量子校验编号", 4)).isEmpty();
    }

    @Test
    void reindexFailsFastWithFriendlyMessageWhenEmbeddingModelMissing() throws Exception {
        RagProperties properties = new RagProperties();
        properties.setVectorStore("pgvector");
        EmbeddingStore<TextSegment> embeddingStore = mock(EmbeddingStore.class);
        KnowledgeService service = newService(properties, null, embeddingStore);

        assertThatThrownBy(service::reindex)
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("AI_ENABLED=true")
                .hasMessageContaining("docker")
                .hasMessageContaining("BM25");
        verify(embeddingStore, never()).removeAll(any(Filter.class));
        verify(embeddingStore, never()).removeAll();
    }

    @Test
    void reindexStagesNewBatchBeforeSwitchingAndCleansRetiredBatchOnNextReindex() throws Exception {
        RagProperties properties = new RagProperties();
        properties.setVectorStore("pgvector");
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        when(embeddingModel.embedAll(anyList())).thenAnswer(invocation -> {
            List<TextSegment> segments = invocation.getArgument(0);
            return Response.from(segments.stream()
                    .map(segment -> Embedding.from(new float[]{0.1f}))
                    .toList());
        });
        EmbeddingStore<TextSegment> embeddingStore = mock(EmbeddingStore.class);
        KnowledgeIndexStateRepository stateRepository = mock(KnowledgeIndexStateRepository.class);
        KnowledgeIndexState existing = new KnowledgeIndexState();
        existing.setId("active");
        existing.setActiveBatch("old-batch");
        when(stateRepository.findById("active")).thenReturn(Optional.of(existing));
        when(stateRepository.save(any(KnowledgeIndexState.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        KnowledgeService service = newService(properties, embeddingModel, embeddingStore, stateRepository);

        service.reindex();

        InOrder inOrder = inOrder(embeddingStore, stateRepository);
        inOrder.verify(embeddingStore).addAll(anyList(), anyList());
        inOrder.verify(stateRepository).save(any(KnowledgeIndexState.class));
        verify(embeddingStore, never()).removeAll(any(Filter.class));
        verify(embeddingStore, never()).removeAll();
        String firstBatch = existing.getActiveBatch();
        assertThat(firstBatch).isNotBlank().isNotEqualTo("old-batch");

        service.reindex();

        String secondBatch = existing.getActiveBatch();
        assertThat(secondBatch).isNotBlank().isNotEqualTo(firstBatch);
        verify(embeddingStore).removeAll(any(Filter.class));
        verify(embeddingStore, never()).removeAll();
    }

    @Test
    void failedEmbeddingLeavesOldIndexUntouched() throws Exception {
        RagProperties properties = new RagProperties();
        properties.setVectorStore("pgvector");
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        when(embeddingModel.embedAll(anyList())).thenThrow(new RuntimeException("embedding down"));
        EmbeddingStore<TextSegment> embeddingStore = mock(EmbeddingStore.class);
        KnowledgeIndexStateRepository stateRepository = mock(KnowledgeIndexStateRepository.class);
        KnowledgeIndexState existing = new KnowledgeIndexState();
        existing.setId("active");
        existing.setActiveBatch("old-batch");
        when(stateRepository.findById("active")).thenReturn(Optional.of(existing));
        KnowledgeService service = newService(properties, embeddingModel, embeddingStore, stateRepository);

        assertThatThrownBy(service::reindex)
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("旧索引保持不变");
        verify(embeddingStore, never()).addAll(anyList(), anyList());
        verify(embeddingStore, never()).removeAll(any(Filter.class));
        verify(stateRepository, never()).save(any(KnowledgeIndexState.class));
        assertThat(existing.getActiveBatch()).isEqualTo("old-batch");
    }

    @Test
    void vectorSearchIsScopedToActiveBatchAfterReindex() throws Exception {
        RagProperties properties = new RagProperties();
        properties.setVectorStore("pgvector");
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        Embedding vector = Embedding.from(new float[]{0.1f, 0.2f});
        when(embeddingModel.embed(anyString())).thenReturn(Response.from(vector));
        when(embeddingModel.embedAll(anyList())).thenAnswer(invocation -> {
            List<TextSegment> segments = invocation.getArgument(0);
            return Response.from(segments.stream().map(segment -> vector).toList());
        });
        EmbeddingStore<TextSegment> embeddingStore = mock(EmbeddingStore.class);
        when(embeddingStore.search(any(EmbeddingSearchRequest.class)))
                .thenReturn(new EmbeddingSearchResult<>(List.of()));
        KnowledgeService service = newService(properties, embeddingModel, embeddingStore);

        service.reindex();
        service.search("退款多久到账", 4);

        ArgumentCaptor<EmbeddingSearchRequest> requestCaptor = ArgumentCaptor.forClass(EmbeddingSearchRequest.class);
        verify(embeddingStore, atLeastOnce()).search(requestCaptor.capture());
        assertThat(requestCaptor.getValue().filter()).isNotNull();
    }

    @Test
    void knowledgeVersionIsStableAndChangesAfterPublishedDocumentsChange() throws Exception {
        KnowledgeService service = newService(new RagProperties(), null, null);
        String initial = service.version();

        assertThat(initial).startsWith("sha256:");
        assertThat(service.publishedSources())
                .contains("faq.md", "refund-policy.md", "shipping-policy.md", "warranty.md");

        service.refreshDocuments(List.of(new KnowledgeService.KnowledgeSource(
                "custom.md", "自定义政策", "# 自定义政策\n\n## 专属条款\n\n麒麟量子专属条款编号 QX-8899。", 2)));

        assertThat(service.version()).isNotEqualTo(initial).startsWith("sha256:");
        assertThat(service.publishedSources()).containsExactly("custom.md");
    }

    @Test
    void frontMatterIsStrippedFromIndexedChunks() throws Exception {
        RagProperties properties = new RagProperties();
        KnowledgeService service = newService(properties, null, null);
        String content = "---\npolicy_key: qxfamily\nversion: 2\n---\n# 元数据测试\n\n## 条款\n\n麒麟元数据条款编号 QX-4321。";
        service.refreshDocuments(List.of(new KnowledgeService.KnowledgeSource(
                "meta.md", "元数据测试", content, 1, "qxfamily", 2, null, null, 0)));

        assertThat(service.search("qxfamily", 3)).isEmpty();
        List<Citation> citations = service.search("麒麟元数据条款编号", 3);
        assertThat(citations).isNotEmpty();
        assertThat(citations.get(0).snippet()).contains("QX-4321").doesNotContain("---").doesNotContain("policy_key");
    }

    @Test
    void versionHashChangesWhenMetadataChanges() throws Exception {
        KnowledgeService service = newService(new RagProperties(), null, null);
        String content = "# 标题\n\n## 条款\n\n同一份正文内容足够长用于哈希比较。";
        service.refreshDocuments(List.of(new KnowledgeService.KnowledgeSource(
                "m.md", "标题", content, 1, "fam", 1, null, null, 0)));
        String first = service.version();
        service.refreshDocuments(List.of(new KnowledgeService.KnowledgeSource(
                "m.md", "标题", content, 1, "fam", 1, LocalDate.of(2026, 1, 1), null, 0)));
        String second = service.version();
        service.refreshDocuments(List.of(new KnowledgeService.KnowledgeSource(
                "m.md", "标题", content, 1, "fam", 1, LocalDate.of(2026, 1, 1), null, 5)));
        assertThat(second).isNotEqualTo(first);
        assertThat(service.version()).isNotEqualTo(second);
    }

    @Test
    void documentMetadataExposesResolvedMetadata() throws Exception {
        KnowledgeService service = newService(new RagProperties(), null, null);
        LocalDate from = LocalDate.of(2026, 1, 1);
        service.refreshDocuments(List.of(new KnowledgeService.KnowledgeSource(
                "meta.md", "元数据", "# 元数据\n\n## 条款\n\n元数据测试正文内容足够长。", 1,
                "qxfamily", 2, from, null, 5)));

        assertThat(service.documentMetadata("meta.md")).contains(
                new KnowledgeService.DocumentMetadata("qxfamily", 2, from, null, 5));
        assertThat(service.documentMetadata("missing.md")).isEmpty();
    }

    @Test
    void reindexStoresVersionMetadataOnEveryChunk() throws Exception {
        RagProperties properties = new RagProperties();
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        when(embeddingModel.embedAll(anyList())).thenAnswer(invocation -> {
            List<TextSegment> segments = invocation.getArgument(0);
            return Response.from(segments.stream().map(segment -> Embedding.from(new float[]{0.1f})).toList());
        });
        EmbeddingStore<TextSegment> embeddingStore = mock(EmbeddingStore.class);
        KnowledgeService service = newService(properties, embeddingModel, embeddingStore);

        service.reindex();

        ArgumentCaptor<List<TextSegment>> captor = ArgumentCaptor.forClass(List.class);
        verify(embeddingStore).addAll(anyList(), captor.capture());
        assertThat(captor.getValue()).anySatisfy(segment -> {
            Metadata metadata = segment.metadata();
            assertThat(metadata.getString("policyKey")).isEqualTo("refund-policy.md");
            assertThat(metadata.getString("effectiveFrom")).isEmpty();
            assertThat(metadata.getString("effectiveTo")).isEmpty();
            assertThat(metadata.getString("priority")).isEqualTo("0");
        });
    }

    @Test
    void vectorMatchesFromInactiveVersionAreFilteredOut() throws Exception {
        RagProperties properties = new RagProperties();
        properties.setVectorStore("pgvector");
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        when(embeddingModel.embed(anyString())).thenReturn(Response.from(Embedding.from(new float[]{0.1f})));
        EmbeddingStore<TextSegment> embeddingStore = mock(EmbeddingStore.class);
        TextSegment oldSegment = TextSegment.from("价格保护期限为 7 天。", new Metadata()
                .put("source", "pp-old.md").put("title", "旧版").put("headingPath", "旧版 > 条款")
                .put("chunkIndex", 0));
        TextSegment newSegment = TextSegment.from("价格保护期限为 15 天。", new Metadata()
                .put("source", "pp-new.md").put("title", "新版").put("headingPath", "新版 > 条款")
                .put("chunkIndex", 0));
        when(embeddingStore.search(any(EmbeddingSearchRequest.class))).thenReturn(new EmbeddingSearchResult<>(List.of(
                new EmbeddingMatch<>(0.95, "id-old", Embedding.from(new float[]{0.1f}), oldSegment),
                new EmbeddingMatch<>(0.85, "id-new", Embedding.from(new float[]{0.1f}), newSegment))));
        KnowledgeService service = newService(properties, embeddingModel, embeddingStore,
                Clock.fixed(Instant.parse("2026-12-29T00:00:00Z"), ZoneOffset.UTC));
        service.refreshDocuments(List.of(
                new KnowledgeService.KnowledgeSource("pp-old.md", "旧版",
                        "# 旧版\n\n## 条款\n\n价格保护期限为 7 天。", 1, "price-protection", 1,
                        LocalDate.of(2025, 1, 1), LocalDate.of(2026, 1, 1), 0),
                new KnowledgeService.KnowledgeSource("pp-new.md", "新版",
                        "# 新版\n\n## 条款\n\n价格保护期限为 15 天。", 1, "price-protection", 2,
                        LocalDate.of(2026, 1, 1), null, 0)));

        List<Citation> citations = service.search("价格保护期限", 4);

        assertThat(citations).extracting(Citation::source).contains("pp-new.md").doesNotContain("pp-old.md");
    }

    @Test
    void vectorMatchesWithoutChunkMetadataAreFilteredOut() throws Exception {
        RagProperties properties = new RagProperties();
        properties.setVectorStore("pgvector");
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        when(embeddingModel.embed(anyString())).thenReturn(Response.from(Embedding.from(new float[]{0.1f})));
        EmbeddingStore<TextSegment> embeddingStore = mock(EmbeddingStore.class);
        TextSegment stale = TextSegment.from("退款到账时间很长。", new Metadata()
                .put("source", "refund-policy.md").put("title", "退款与退货政策"));
        when(embeddingStore.search(any(EmbeddingSearchRequest.class)))
                .thenReturn(new EmbeddingSearchResult<>(List.of(
                        new EmbeddingMatch<>(0.99, "id-stale", Embedding.from(new float[]{0.1f}), stale))));
        KnowledgeService service = newService(properties, embeddingModel, embeddingStore);

        List<Citation> citations = service.search("退款多久到账", 4);

        assertThat(citations).isNotEmpty().allSatisfy(citation ->
                assertThat(citation.snippet()).doesNotContain("退款到账时间很长"));
    }

    @Test
    void legacyDatabaseContentStartingWithHorizontalRuleStillIndexes() throws Exception {
        KnowledgeService service = newService(new RagProperties(), null, null);
        String legacy = "---\n\n## 历史章节\n\n麒麟遗留条款编号 QX-7788。";
        service.refreshDocuments(List.of(new KnowledgeService.KnowledgeSource(
                "legacy.md", "历史文档", legacy, 1)));

        List<Citation> citations = service.search("麒麟遗留条款编号", 3);

        assertThat(citations).isNotEmpty();
        assertThat(citations.get(0).snippet()).contains("QX-7788");
    }

    private KnowledgeService newService(RagProperties properties, EmbeddingModel embeddingModel,
                                        EmbeddingStore<TextSegment> embeddingStore, Clock clock) throws Exception {
        ObjectProvider<EmbeddingModel> modelProvider = mock(ObjectProvider.class);
        when(modelProvider.getIfAvailable()).thenReturn(embeddingModel);
        ObjectProvider<EmbeddingStore<TextSegment>> storeProvider = mock(ObjectProvider.class);
        when(storeProvider.getIfAvailable()).thenReturn(embeddingStore);
        KnowledgeService service = new KnowledgeService(properties, modelProvider, storeProvider,
                mock(KnowledgeIndexStateRepository.class),
                com.support.agent.common.observability.TraceSpans.noop(), clock);
        service.loadDocuments();
        return service;
    }

    private KnowledgeService newService(RagProperties properties, EmbeddingModel embeddingModel,
                                        EmbeddingStore<TextSegment> embeddingStore) throws Exception {
        return newService(properties, embeddingModel, embeddingStore, mock(KnowledgeIndexStateRepository.class));
    }

    private KnowledgeService newService(RagProperties properties, EmbeddingModel embeddingModel,
                                        EmbeddingStore<TextSegment> embeddingStore,
                                        KnowledgeIndexStateRepository stateRepository) throws Exception {
        ObjectProvider<EmbeddingModel> modelProvider = mock(ObjectProvider.class);
        when(modelProvider.getIfAvailable()).thenReturn(embeddingModel);
        ObjectProvider<EmbeddingStore<TextSegment>> storeProvider = mock(ObjectProvider.class);
        when(storeProvider.getIfAvailable()).thenReturn(embeddingStore);
        KnowledgeService service = new KnowledgeService(properties, modelProvider, storeProvider, stateRepository);
        service.loadDocuments();
        return service;
    }
}
