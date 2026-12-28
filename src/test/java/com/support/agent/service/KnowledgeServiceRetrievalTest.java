package com.support.agent.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.support.agent.config.RagProperties;
import com.support.agent.model.dto.chat.Citation;
import com.support.agent.model.dto.knowledge.ReindexResult;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingSearchResult;
import dev.langchain4j.store.embedding.EmbeddingStore;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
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
    void weakQueryMatchingOnlyGenericOrderWordReturnsNoCitations() throws Exception {
        KnowledgeService service = newService(new RagProperties(), null, null);

        assertThat(service.search("订单 ORD-2026001 到哪了？价格规则是什么？", 4)).isEmpty();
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

        assertThat(result.documents()).isEqualTo(4);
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

    private KnowledgeService newService(RagProperties properties, EmbeddingModel embeddingModel,
                                        EmbeddingStore<TextSegment> embeddingStore) throws Exception {
        ObjectProvider<EmbeddingModel> modelProvider = mock(ObjectProvider.class);
        when(modelProvider.getIfAvailable()).thenReturn(embeddingModel);
        ObjectProvider<EmbeddingStore<TextSegment>> storeProvider = mock(ObjectProvider.class);
        when(storeProvider.getIfAvailable()).thenReturn(embeddingStore);
        KnowledgeService service = new KnowledgeService(properties, modelProvider, storeProvider);
        service.loadDocuments();
        return service;
    }
}
