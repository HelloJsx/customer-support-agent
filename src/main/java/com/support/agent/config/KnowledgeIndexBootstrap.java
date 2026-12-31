package com.support.agent.config;

import com.support.agent.model.dto.knowledge.ReindexResult;
import com.support.agent.service.KnowledgeService;
import com.support.agent.service.SchedulerLock;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingStore;
import java.time.Duration;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * When pgvector is enabled, indexes the bundled knowledge documents on startup if the embedding
 * table is still empty. A scheduler lock keeps multiple instances from reindexing concurrently;
 * failures are logged and never block application startup; operators can always trigger indexing
 * manually via {@code POST /api/v1/knowledge/reindex}.
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "app.rag", name = "vector-store", havingValue = "pgvector")
public class KnowledgeIndexBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeIndexBootstrap.class);
    private static final String LOCK_NAME = "knowledge-index-bootstrap";
    private static final Duration LOCK_LEASE = Duration.ofMinutes(10);

    private final KnowledgeService knowledgeService;
    private final RagProperties properties;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectProvider<EmbeddingModel> embeddingModelProvider;
    private final ObjectProvider<EmbeddingStore<TextSegment>> embeddingStoreProvider;
    private final SchedulerLock schedulerLock;

    @Override
    public void run(ApplicationArguments args) {
        if (!properties.isAutoReindex()) {
            return;
        }
        if (embeddingModelProvider.getIfAvailable() == null || embeddingStoreProvider.getIfAvailable() == null) {
            log.warn("pgvector enabled but embedding model/store is unavailable "
                    + "(check AI_ENABLED and embedding settings); skipping automatic reindex");
            return;
        }
        schedulerLock.runExclusive(LOCK_NAME, LOCK_LEASE, this::reindexIfEmptyLocked);
    }

    private void reindexIfEmptyLocked() {
        try {
            Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM knowledge_embedding", Long.class);
            if (count != null && count > 0) {
                log.info("knowledge_embedding already contains {} rows; skipping automatic reindex", count);
                return;
            }
            log.info("knowledge_embedding is empty, indexing knowledge documents at startup");
            ReindexResult result = knowledgeService.reindex();
            log.info("Automatic knowledge reindex completed: {} documents, {} segments",
                    result.documents(), result.segments());
        } catch (Exception ex) {
            log.warn("Automatic knowledge reindex failed ({}). "
                    + "Trigger it manually via POST /api/v1/knowledge/reindex", ex.getMessage());
        }
    }
}
