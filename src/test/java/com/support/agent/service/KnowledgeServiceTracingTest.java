package com.support.agent.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.support.agent.common.observability.TraceSpans;
import com.support.agent.config.RagProperties;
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
import io.micrometer.tracing.test.simple.SimpleTracer;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

@SuppressWarnings("unchecked")
class KnowledgeServiceTracingTest {

    @Test
    void vectorRetrievalCreatesSpanWithResultCount() throws Exception {
        RagProperties properties = new RagProperties();
        properties.setVectorStore("pgvector");
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        when(embeddingModel.embed(anyString()))
                .thenReturn(Response.from(Embedding.from(new float[]{0.1f})));
        EmbeddingStore<TextSegment> embeddingStore = mock(EmbeddingStore.class);
        TextSegment segment = TextSegment.from(
                "审批通过后 1 到 3 个工作日到账。",
                new Metadata()
                        .put("source", "refund-policy.md")
                        .put("title", "退款政策")
                        .put("headingPath", "退款与退货政策 > 退款到账时间")
                        .put("chunkIndex", 2));
        when(embeddingStore.search(any(EmbeddingSearchRequest.class))).thenReturn(
                new EmbeddingSearchResult<>(List.of(
                        new EmbeddingMatch<>(0.93, "id-1", Embedding.from(new float[]{0.1f}), segment))));
        ObjectProvider<EmbeddingModel> modelProvider = mock(ObjectProvider.class);
        when(modelProvider.getIfAvailable()).thenReturn(embeddingModel);
        ObjectProvider<EmbeddingStore<TextSegment>> storeProvider = mock(ObjectProvider.class);
        when(storeProvider.getIfAvailable()).thenReturn(embeddingStore);
        SimpleTracer tracer = new SimpleTracer();
        KnowledgeService service = new KnowledgeService(properties, modelProvider, storeProvider,
                mock(KnowledgeIndexStateRepository.class), new TraceSpans(tracer));
        service.loadDocuments();

        service.search("退款多久到账", 4);

        assertThat(tracer.getSpans()).anySatisfy(span -> {
            assertThat(span.getName()).isEqualTo("knowledge.vector_search");
            assertThat(span.getTags())
                    .containsEntry("knowledge.vector.top_k", "4")
                    .containsEntry("knowledge.vector.status", "ok")
                    .containsEntry("knowledge.vector.results", "1");
        });
    }

    @Test
    void vectorRetrievalFailureIsRecordedOnSpanAndFallsBack() {
        RagProperties properties = new RagProperties();
        properties.setVectorStore("pgvector");
        EmbeddingModel embeddingModel = mock(EmbeddingModel.class);
        when(embeddingModel.embed(anyString())).thenThrow(new RuntimeException("embedding down"));
        EmbeddingStore<TextSegment> embeddingStore = mock(EmbeddingStore.class);
        ObjectProvider<EmbeddingModel> modelProvider = mock(ObjectProvider.class);
        when(modelProvider.getIfAvailable()).thenReturn(embeddingModel);
        ObjectProvider<EmbeddingStore<TextSegment>> storeProvider = mock(ObjectProvider.class);
        when(storeProvider.getIfAvailable()).thenReturn(embeddingStore);
        SimpleTracer tracer = new SimpleTracer();
        KnowledgeService service = new KnowledgeService(properties, modelProvider, storeProvider,
                mock(KnowledgeIndexStateRepository.class), new TraceSpans(tracer));

        service.search("退款多久到账", 4);

        assertThat(tracer.getSpans()).anySatisfy(span -> {
            assertThat(span.getName()).isEqualTo("knowledge.vector_search");
            assertThat(span.getTags()).containsEntry("knowledge.vector.status", "error");
            assertThat(span.getError()).isNotNull();
        });
    }
}
