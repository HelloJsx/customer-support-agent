package com.support.agent.service;

import com.support.agent.common.exception.BusinessException;
import com.support.agent.common.exception.ErrorCode;
import com.support.agent.common.observability.TraceSpans;
import com.support.agent.config.RagProperties;
import com.support.agent.model.dto.chat.Citation;
import com.support.agent.model.dto.knowledge.ReindexResult;
import com.support.agent.model.entity.KnowledgeIndexState;
import com.support.agent.repository.KnowledgeIndexStateRepository;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.filter.MetadataFilterBuilder;
import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * Retrieval layer for the knowledge agent.
 *
 * <p>Markdown documents are chunked by heading hierarchy with {@code headingPath} and
 * {@code chunkIndex} metadata. Keyword retrieval uses in-memory BM25 with an absolute minimum
 * relevance score; when an embedding model and vector store are available both retrievers run and
 * their ranked lists are fused with Reciprocal Rank Fusion (RRF). The final result applies a
 * per-document chunk cap and a global top-K budget.</p>
 *
 * <p>The in-memory index is an immutable snapshot swapped atomically via
 * {@link AtomicReference}, so publishing/archiving a document or rebuilding the vector index never
 * exposes a half-built or empty index to concurrent searches.</p>
 */
@Service
public class KnowledgeService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeService.class);
    private static final Pattern TEXT_TOKEN = Pattern.compile("[\\p{IsHan}]+|[a-zA-Z0-9]{2,}");
    private static final Set<String> STOP_TOKENS = Set.of(
            "怎么", "什么", "如何", "多久", "是否", "可以", "我们", "你们", "他们",
            "请问", "一下", "这个", "那个", "哪些", "哪个", "多少", "为什么", "时候");
    private static final int MAX_SNIPPET_LENGTH = 1000;
    private static final int MAX_QUERY_TOKENS = 120;
    static final String ACTIVE_INDEX_STATE_ID = "active";
    private static final String INDEX_BATCH_KEY = "indexBatch";

    private final RagProperties properties;
    private final ObjectProvider<EmbeddingModel> embeddingModelProvider;
    private final ObjectProvider<EmbeddingStore<TextSegment>> embeddingStoreProvider;
    private final KnowledgeIndexStateRepository indexStateRepository;
    private final TraceSpans traceSpans;
    private final Clock clock;
    private final KnowledgeIndexRefreshPublisher refreshPublisher;
    private final AtomicReference<IndexSnapshot> index = new AtomicReference<>(IndexSnapshot.empty());
    private volatile String activeBatch;
    private volatile String retiredBatch;

    @Autowired
    public KnowledgeService(RagProperties properties, ObjectProvider<EmbeddingModel> embeddingModelProvider,
                            ObjectProvider<EmbeddingStore<TextSegment>> embeddingStoreProvider,
                            KnowledgeIndexStateRepository indexStateRepository, TraceSpans traceSpans,
                            KnowledgeIndexRefreshPublisher refreshPublisher) {
        this(properties, embeddingModelProvider, embeddingStoreProvider, indexStateRepository, traceSpans,
                Clock.systemUTC(), refreshPublisher);
    }

    public KnowledgeService(RagProperties properties, ObjectProvider<EmbeddingModel> embeddingModelProvider,
                            ObjectProvider<EmbeddingStore<TextSegment>> embeddingStoreProvider,
                            KnowledgeIndexStateRepository indexStateRepository, TraceSpans traceSpans) {
        this(properties, embeddingModelProvider, embeddingStoreProvider, indexStateRepository, traceSpans,
                Clock.systemUTC(), () -> {
                });
    }

    public KnowledgeService(RagProperties properties, ObjectProvider<EmbeddingModel> embeddingModelProvider,
                            ObjectProvider<EmbeddingStore<TextSegment>> embeddingStoreProvider,
                            KnowledgeIndexStateRepository indexStateRepository, TraceSpans traceSpans, Clock clock) {
        this(properties, embeddingModelProvider, embeddingStoreProvider, indexStateRepository, traceSpans,
                clock, () -> {
                });
    }

    private KnowledgeService(RagProperties properties, ObjectProvider<EmbeddingModel> embeddingModelProvider,
                             ObjectProvider<EmbeddingStore<TextSegment>> embeddingStoreProvider,
                             KnowledgeIndexStateRepository indexStateRepository, TraceSpans traceSpans, Clock clock,
                             KnowledgeIndexRefreshPublisher refreshPublisher) {
        this.properties = properties;
        this.embeddingModelProvider = embeddingModelProvider;
        this.embeddingStoreProvider = embeddingStoreProvider;
        this.indexStateRepository = indexStateRepository;
        this.traceSpans = traceSpans;
        this.clock = clock;
        this.refreshPublisher = refreshPublisher;
    }

    /** Convenience constructor for tests and direct instantiation (tracing disabled). */
    public KnowledgeService(RagProperties properties, ObjectProvider<EmbeddingModel> embeddingModelProvider,
                            ObjectProvider<EmbeddingStore<TextSegment>> embeddingStoreProvider,
                            KnowledgeIndexStateRepository indexStateRepository) {
        this(properties, embeddingModelProvider, embeddingStoreProvider, indexStateRepository,
                TraceSpans.noop());
    }

    @PostConstruct
    void loadDocuments() throws IOException {
        List<KnowledgeSource> sources = ClasspathKnowledgeDocuments.load(properties.getKnowledgePath()).stream()
                .map(seed -> new KnowledgeSource(seed.docKey(), seed.title(), seed.contentMd(), 1,
                        seed.metadata().policyKey(), seed.metadata().version(),
                        seed.metadata().effectiveFrom(), seed.metadata().effectiveTo(),
                        seed.metadata().priority()))
                .toList();
        refreshDocuments(sources);
        loadActiveBatch();
        log.info("Loaded {} seeded knowledge documents ({} heading chunks)",
                sources.size(), index.get().chunks().size());
    }

    /**
     * Replaces the published document set and atomically swaps the immutable retrieval snapshot.
     */
    public void refreshDocuments(List<KnowledgeSource> sources) {
        index.set(buildSnapshot(sources));
    }

    /** Reloads the active vector index batch from {@code knowledge_index_state}. */
    public void reloadActiveBatch() {
        loadActiveBatch();
    }

    private void loadActiveBatch() {
        try {
            Optional<KnowledgeIndexState> state = Optional.ofNullable(
                            indexStateRepository.findById(ACTIVE_INDEX_STATE_ID))
                    .flatMap(optional -> optional);
            activeBatch = state.map(KnowledgeIndexState::getActiveBatch).orElse(null);
        } catch (Exception ex) {
            log.warn("Failed to load active knowledge vector batch: {}", ex.getMessage());
            activeBatch = null;
        }
    }

    private IndexSnapshot buildSnapshot(List<KnowledgeSource> sources) {
        if (sources == null || sources.isEmpty()) {
            return IndexSnapshot.empty();
        }
        List<KnowledgeSource> ordered = sources.stream()
                .filter(source -> source != null && StringUtils.hasText(source.docKey())
                        && StringUtils.hasText(source.contentMd()))
                .sorted(Comparator.comparing(KnowledgeSource::docKey))
                .toList();
        List<KnowledgeChunk> indexedChunks = new ArrayList<>();
        Map<String, Integer> documentFrequency = new HashMap<>();
        int totalLength = 0;
        for (KnowledgeSource source : ordered) {
            String title = StringUtils.hasText(source.title()) ? source.title() : source.docKey();
            String body = indexableBody(source);
            for (KnowledgeChunker.Chunk chunk : KnowledgeChunker.chunk(source.docKey(), title, body)) {
                List<String> tokens = tokenize(chunk.headingPath() + " " + chunk.text());
                Map<String, Integer> termFrequencies = new LinkedHashMap<>();
                for (String token : tokens) {
                    termFrequencies.merge(token, 1, Integer::sum);
                }
                indexedChunks.add(new KnowledgeChunk(
                        chunk.source(), chunk.title(), chunk.headingPath(), chunk.chunkIndex(),
                        chunk.text(), Map.copyOf(termFrequencies), tokens.size(), source.docVersion(),
                        source.policyKey(), source.effectiveFrom(), source.effectiveTo(), source.priority()));
                for (String token : termFrequencies.keySet()) {
                    documentFrequency.merge(token, 1, Integer::sum);
                }
                totalLength += tokens.size();
            }
        }
        double averageLength = indexedChunks.isEmpty() ? 0 : (double) totalLength / indexedChunks.size();
        return new IndexSnapshot(
                List.copyOf(ordered),
                List.copyOf(indexedChunks),
                Map.copyOf(documentFrequency),
                averageLength);
    }

    /**
     * Returns the markdown body to index. Classpath seeds and admin writes are validated before
     * reaching the index, but legacy database rows created before front matter existed may start
     * with {@code ---} as plain markdown; those fall back to the raw content instead of breaking
     * startup or the publish/archive path.
     */
    private String indexableBody(KnowledgeSource source) {
        try {
            return KnowledgeMarkdown.parse(source.docKey(), source.contentMd()).body();
        } catch (IllegalArgumentException ex) {
            log.warn("Failed to parse front matter for knowledge document {}, indexing raw content: {}",
                    source.docKey(), ex.getMessage());
            return source.contentMd();
        }
    }

    public List<Citation> search(String query, Integer topK) {
        if (!StringUtils.hasText(query)) {
            return List.of();
        }
        Instant reference = KnowledgeReferenceDate.resolve(query, Instant.now(clock));
        return searchSnapshot(index.get(), query, topK, true, reference);
    }

    /**
     * Searches an explicit document set without mutating the active index; used for draft preview.
     * Preview does not apply effective-window or policy-family arbitration.
     */
    public List<Citation> searchDocuments(List<KnowledgeSource> documents, String query, Integer topK) {
        if (!StringUtils.hasText(query)) {
            return List.of();
        }
        return searchSnapshot(buildSnapshot(documents), query, topK, false, null);
    }

    private List<Citation> searchSnapshot(IndexSnapshot snapshot, String query, Integer topK,
                                          boolean includeVector, Instant reference) {
        int limit = topK == null ? properties.getTopK() : Math.max(1, topK);
        List<KnowledgeChunk> active = activeChunks(snapshot.chunks(), reference);
        List<Candidate> keyword = keywordCandidates(query, active);
        Set<String> activeKeys = active.stream()
                .map(chunk -> chunkKey(chunk.source(), chunk.headingPath(), chunk.chunkIndex()))
                .collect(Collectors.toCollection(LinkedHashSet::new));
        List<Candidate> vector = includeVector ? vectorCandidates(query, limit, activeKeys) : List.of();
        List<Candidate> ranked;
        if (vector.isEmpty()) {
            ranked = keyword;
        } else if (keyword.isEmpty()) {
            ranked = vector;
        } else {
            ranked = fuseRrf(keyword, vector);
        }
        return selectWithinBudget(ranked, limit);
    }

    private List<KnowledgeChunk> activeChunks(List<KnowledgeChunk> chunks, Instant reference) {
        if (reference == null) {
            return chunks;
        }
        List<KnowledgeChunk> effective = chunks.stream()
                .filter(chunk -> isEffective(chunk, reference))
                .toList();
        if (effective.isEmpty()) {
            return effective;
        }
        Map<String, KnowledgeChunk> winners = new LinkedHashMap<>();
        for (KnowledgeChunk chunk : effective) {
            winners.merge(chunk.policyKey(), chunk,
                    (current, candidate) -> WINNER_ORDER.compare(candidate, current) < 0 ? candidate : current);
        }
        Set<String> winningSources = new LinkedHashSet<>();
        for (KnowledgeChunk winner : winners.values()) {
            winningSources.add(winner.source());
        }
        return effective.stream().filter(chunk -> winningSources.contains(chunk.source())).toList();
    }

    private static final java.util.Comparator<KnowledgeChunk> WINNER_ORDER = (a, b) -> {
        int result = Integer.compare(b.priority(), a.priority());
        if (result != 0) {
            return result;
        }
        LocalDate aFrom = a.effectiveFrom() == null ? LocalDate.MIN : a.effectiveFrom();
        LocalDate bFrom = b.effectiveFrom() == null ? LocalDate.MIN : b.effectiveFrom();
        result = bFrom.compareTo(aFrom);
        if (result != 0) {
            return result;
        }
        result = Integer.compare(b.docVersion(), a.docVersion());
        if (result != 0) {
            return result;
        }
        return a.source().compareTo(b.source());
    };

    private boolean isEffective(KnowledgeChunk chunk, Instant reference) {
        boolean started = chunk.effectiveFrom() == null
                || !reference.isBefore(KnowledgeReferenceDate.startOfDay(chunk.effectiveFrom()));
        boolean notEnded = chunk.effectiveTo() == null
                || reference.isBefore(KnowledgeReferenceDate.startOfDay(chunk.effectiveTo()));
        return started && notEnded;
    }

    public boolean isVectorSearchAvailable() {
        return embeddingModelProvider.getIfAvailable() != null
                && embeddingStoreProvider.getIfAvailable() != null;
    }

    /** Stable content hash of the published knowledge snapshot and active vector batch. */
    public String version() {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (KnowledgeSource source : index.get().documents()) {
                digest.update(source.docKey().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                digest.update(Integer.toString(source.version()).getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                digest.update(Integer.toString(source.docVersion()).getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                digest.update(source.policyKey().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                digest.update(String.valueOf(source.effectiveFrom()).getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                digest.update(String.valueOf(source.effectiveTo()).getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                digest.update(Integer.toString(source.priority()).getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                digest.update(source.contentMd().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            String batch = activeBatch;
            if (StringUtils.hasText(batch)) {
                digest.update(batch.getBytes(StandardCharsets.UTF_8));
            }
            return "sha256:" + HexFormat.of().formatHex(digest.digest()).substring(0, 16);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    public Set<String> publishedSources() {
        return index.get().documents().stream()
                .map(KnowledgeSource::docKey)
                .collect(Collectors.toUnmodifiableSet());
    }

    /** Version metadata of a published document in the current snapshot, if present. */
    public Optional<DocumentMetadata> documentMetadata(String docKey) {
        if (!StringUtils.hasText(docKey)) {
            return Optional.empty();
        }
        return index.get().documents().stream()
                .filter(source -> source.docKey().equals(docKey))
                .findFirst()
                .map(source -> new DocumentMetadata(source.policyKey(), source.docVersion(),
                        source.effectiveFrom(), source.effectiveTo(), source.priority()));
    }

    public ReindexResult reindex() {
        EmbeddingModel embeddingModel = embeddingModelProvider.getIfAvailable();
        EmbeddingStore<TextSegment> embeddingStore = embeddingStoreProvider.getIfAvailable();
        if (embeddingModel == null || embeddingStore == null) {
            throw new BusinessException(ErrorCode.INVALID_STATE,
                    "向量索引重建不可用：未检测到 EmbeddingModel 或向量库。"
                            + "若当前为 docker profile（默认 RAG_VECTOR_STORE=pgvector），"
                            + "请同时设置 AI_ENABLED=true 以启用 EmbeddingModel；"
                            + "否则请将 RAG_VECTOR_STORE 配置为 pgvector。"
                            + "未启用向量检索时系统会自动使用 BM25 关键词检索。");
        }
        IndexSnapshot snapshot = index.get();
        if (snapshot.chunks().isEmpty()) {
            return new ReindexResult(snapshot.documents().size(), 0, Instant.now());
        }

        String batchId = "kb-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        List<TextSegment> segments = new ArrayList<>(snapshot.chunks().size());
        for (KnowledgeChunk chunk : snapshot.chunks()) {
            Metadata metadata = new Metadata()
                    .put("source", chunk.source())
                    .put("title", chunk.title())
                    .put("headingPath", chunk.headingPath())
                    .put("chunkIndex", chunk.chunkIndex())
                    .put("docKey", chunk.source())
                    .put("docVersion", chunk.docVersion())
                    .put("policyKey", chunk.policyKey())
                    .put("effectiveFrom", chunk.effectiveFrom() == null ? "" : chunk.effectiveFrom().toString())
                    .put("effectiveTo", chunk.effectiveTo() == null ? "" : chunk.effectiveTo().toString())
                    .put("priority", Integer.toString(chunk.priority()))
                    .put(INDEX_BATCH_KEY, batchId);
            segments.add(TextSegment.from(chunk.text(), metadata));
        }

        List<Embedding> embeddings;
        try {
            embeddings = embeddingModel.embedAll(segments).content();
        } catch (Exception ex) {
            log.warn("Failed to embed knowledge chunks during reindex: {}", ex.getMessage());
            throw new BusinessException(ErrorCode.AI_UNAVAILABLE,
                    "向量索引重建失败：Embedding 服务不可用，旧索引保持不变，请稍后重试");
        }
        if (embeddings == null || embeddings.size() != segments.size()) {
            throw new BusinessException(ErrorCode.AI_UNAVAILABLE,
                    "向量索引重建失败：Embedding 返回数量不匹配，旧索引保持不变");
        }

        String previousBatch = activeBatch;
        String previousRetiredBatch = retiredBatch;
        try {
            // Write the new batch alongside the currently active one; searches keep using the old
            // batch until the switch completes, so there is no empty-index window.
            embeddingStore.addAll(embeddings, segments);
        } catch (Exception ex) {
            log.warn("Failed to write new knowledge vector batch {}: {}", batchId, ex.getMessage());
            removeBatch(embeddingStore, batchId);
            throw new BusinessException(ErrorCode.AI_UNAVAILABLE,
                    "向量索引重建失败：写入新批次失败，旧索引保持不变");
        }
        try {
            persistActiveBatch(batchId);
        } catch (Exception ex) {
            log.warn("Failed to switch active knowledge vector batch {}: {}", batchId, ex.getMessage());
            removeBatch(embeddingStore, batchId);
            throw new BusinessException(ErrorCode.INTERNAL_ERROR,
                    "向量索引重建失败：切换生效批次失败，旧索引保持不变");
        }
        activeBatch = batchId;
        retiredBatch = previousBatch;
        // Keep the previous batch for one more generation so instances that have not yet processed
        // the refresh signal can still run vector search against it instead of getting no hits.
        if (StringUtils.hasText(previousRetiredBatch)
                && !previousRetiredBatch.equals(batchId)
                && !previousRetiredBatch.equals(previousBatch)) {
            removeBatch(embeddingStore, previousRetiredBatch);
        }
        refreshPublisher.publishRefresh();
        log.info("Rebuilt knowledge vector index batch {}: {} segments from {} documents",
                batchId, segments.size(), snapshot.documents().size());
        return new ReindexResult(snapshot.documents().size(), segments.size(), Instant.now());
    }

    private void persistActiveBatch(String batchId) {
        KnowledgeIndexState state = Optional.ofNullable(indexStateRepository.findById(ACTIVE_INDEX_STATE_ID))
                .flatMap(optional -> optional)
                .orElseGet(() -> {
                    KnowledgeIndexState created = new KnowledgeIndexState();
                    created.setId(ACTIVE_INDEX_STATE_ID);
                    return created;
                });
        state.setActiveBatch(batchId);
        indexStateRepository.save(state);
    }

    private void removeBatch(EmbeddingStore<TextSegment> embeddingStore, String batchId) {
        if (!StringUtils.hasText(batchId)) {
            return;
        }
        try {
            embeddingStore.removeAll(MetadataFilterBuilder.metadataKey(INDEX_BATCH_KEY).isEqualTo(batchId));
        } catch (Exception ex) {
            log.warn("Failed to remove knowledge vector batch {}: {}", batchId, ex.getMessage());
        }
    }

    private List<Candidate> keywordCandidates(String query, List<KnowledgeChunk> activeChunks) {
        Set<String> queryTokens = new LinkedHashSet<>(tokenize(query));
        if (queryTokens.isEmpty() || activeChunks.isEmpty()) {
            return List.of();
        }
        Map<String, Integer> documentFrequency = new HashMap<>();
        int totalLength = 0;
        for (KnowledgeChunk chunk : activeChunks) {
            for (String token : chunk.termFrequencies().keySet()) {
                documentFrequency.merge(token, 1, Integer::sum);
            }
            totalLength += chunk.tokenCount();
        }
        double averageChunkLength = (double) totalLength / activeChunks.size();
        double minScore = properties.getKeywordMinScore();
        List<Candidate> candidates = new ArrayList<>();
        for (KnowledgeChunk chunk : activeChunks) {
            double score = bm25(queryTokens, chunk, documentFrequency, activeChunks.size(), averageChunkLength);
            if (score <= 0 || score < minScore) {
                continue;
            }
            double normalized = score / (score + 1.0);
            Citation citation = new Citation(
                    chunk.source(), chunk.title(), chunk.text(),
                    round(normalized), chunk.headingPath(), chunk.chunkIndex());
            candidates.add(new Candidate(
                    chunkKey(chunk.source(), chunk.headingPath(), chunk.chunkIndex()),
                    citation, score));
        }
        candidates.sort(Comparator.comparingDouble(Candidate::score).reversed()
                .thenComparing(candidate -> candidate.citation().source())
                .thenComparingInt(candidate -> candidate.citation().chunkIndex()));
        if (candidates.isEmpty()) {
            return candidates;
        }
        double relativeFloor = candidates.get(0).score() * 0.35;
        return candidates.stream()
                .filter(candidate -> candidate.score() >= relativeFloor)
                .toList();
    }

    private double bm25(Set<String> queryTokens, KnowledgeChunk chunk, Map<String, Integer> documentFrequency,
                        int corpusSize, double averageChunkLength) {
        if (chunk.tokenCount() == 0 || corpusSize == 0) {
            return 0;
        }
        double k1 = 1.2;
        double b = 0.75;
        double avgLength = Math.max(1.0, averageChunkLength);
        double score = 0;
        for (String token : queryTokens) {
            Integer termFrequency = chunk.termFrequencies().get(token);
            if (termFrequency == null || termFrequency <= 0) {
                continue;
            }
            int frequency = documentFrequency.getOrDefault(token, 0);
            double idf = Math.log(1.0 + (corpusSize - frequency + 0.5) / (frequency + 0.5));
            double denominator = termFrequency + k1 * (1.0 - b + b * chunk.tokenCount() / avgLength);
            score += idf * (termFrequency * (k1 + 1.0)) / denominator;
        }
        return score;
    }

    private List<Candidate> vectorCandidates(String query, int limit, Set<String> activeKeys) {
        EmbeddingModel embeddingModel = embeddingModelProvider.getIfAvailable();
        EmbeddingStore<TextSegment> embeddingStore = embeddingStoreProvider.getIfAvailable();
        if (embeddingModel == null || embeddingStore == null) {
            return List.of();
        }
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("knowledge.vector.top_k", Integer.toString(limit));
        tags.put("knowledge.vector.min_score", Double.toString(properties.getMinScore()));
        tags.put("knowledge.vector.filtered_batch", Boolean.toString(StringUtils.hasText(activeBatch)));
        try {
            return traceSpans.observe("knowledge.vector_search", tags,
                    () -> searchVectorStore(query, limit, embeddingModel, embeddingStore, activeKeys));
        } catch (Exception ex) {
            log.warn("Vector search failed, falling back to BM25 keyword search: {}", ex.getMessage());
            return List.of();
        }
    }

    private List<Candidate> searchVectorStore(String query, int limit, EmbeddingModel embeddingModel,
                                              EmbeddingStore<TextSegment> embeddingStore, Set<String> activeKeys) {
        try {
            Embedding queryEmbedding = embeddingModel.embed(query).content();
            var requestBuilder = EmbeddingSearchRequest.builder()
                    .queryEmbedding(queryEmbedding)
                    .maxResults(Math.max(limit * 4, limit))
                    .minScore(properties.getMinScore());
            if (StringUtils.hasText(activeBatch)) {
                requestBuilder.filter(MetadataFilterBuilder.metadataKey(INDEX_BATCH_KEY).isEqualTo(activeBatch));
            }
            EmbeddingSearchRequest request = requestBuilder.build();
            List<Candidate> candidates = new ArrayList<>();
            for (EmbeddingMatch<TextSegment> match : embeddingStore.search(request).matches()) {
                if (match.score() == null || match.score() < properties.getMinScore()) {
                    continue;
                }
                TextSegment segment = match.embedded();
                Metadata metadata = segment == null ? null : segment.metadata();
                String source = metadata == null ? "unknown" : metadata.getString("source");
                String title = metadata == null ? "知识库" : metadata.getString("title");
                String headingPath = metadata == null ? null : metadata.getString("headingPath");
                int chunkIndex = chunkIndex(metadata);
                String snippet = truncate(segment == null || segment.text() == null ? "" : segment.text(),
                        MAX_SNIPPET_LENGTH);
                Citation citation = new Citation(
                        source == null ? "unknown" : source,
                        title == null ? "知识库" : title,
                        snippet,
                        round(match.score()),
                        headingPath,
                        chunkIndex);
                String key = chunkKey(citation.source(),
                        StringUtils.hasText(headingPath) ? headingPath : snippet, chunkIndex);
                if (!activeKeys.contains(key)) {
                    continue;
                }
                candidates.add(new Candidate(key, citation, match.score()));
            }
            candidates.sort(Comparator.comparingDouble(Candidate::score).reversed()
                    .thenComparing(candidate -> candidate.citation().source())
                    .thenComparingInt(candidate -> candidate.citation().chunkIndex()));
            traceSpans.tagCurrent("knowledge.vector.results", candidates.size());
            traceSpans.tagCurrent("knowledge.vector.status", "ok");
            return candidates;
        } catch (RuntimeException ex) {
            traceSpans.tagCurrent("knowledge.vector.status", "error");
            throw ex;
        }
    }

    private List<Candidate> fuseRrf(List<Candidate> keyword, List<Candidate> vector) {
        int k = Math.max(1, properties.getRrfK());
        Map<String, Candidate> byKey = new LinkedHashMap<>();
        Map<String, Double> scores = new LinkedHashMap<>();
        Map<String, Integer> bestRank = new LinkedHashMap<>();
        accumulateRanks(keyword, k, byKey, scores, bestRank);
        accumulateRanks(vector, k, byKey, scores, bestRank);
        double maxRrfScore = 2.0 / (k + 1);
        List<Candidate> fused = new ArrayList<>(scores.size());
        for (Map.Entry<String, Double> entry : scores.entrySet()) {
            Candidate existing = byKey.get(entry.getKey());
            double normalized = Math.min(1.0, entry.getValue() / maxRrfScore);
            fused.add(new Candidate(
                    entry.getKey(),
                    existing.citation().withScore(round(normalized)),
                    normalized));
        }
        fused.sort(Comparator.comparingDouble(Candidate::score).reversed()
                .thenComparingInt(candidate -> bestRank.getOrDefault(candidate.key(), Integer.MAX_VALUE))
                .thenComparing(candidate -> candidate.citation().source())
                .thenComparingInt(candidate -> candidate.citation().chunkIndex()));
        return fused;
    }

    private void accumulateRanks(List<Candidate> ranked, int k, Map<String, Candidate> byKey,
                                 Map<String, Double> scores, Map<String, Integer> bestRank) {
        for (int i = 0; i < ranked.size(); i++) {
            int rank = i + 1;
            Candidate candidate = ranked.get(i);
            byKey.putIfAbsent(candidate.key(), candidate);
            scores.merge(candidate.key(), 1.0 / (k + rank), Double::sum);
            bestRank.merge(candidate.key(), rank, Math::min);
        }
    }

    private List<Citation> selectWithinBudget(List<Candidate> ranked, int limit) {
        int maxPerDocument = Math.max(1, properties.getMaxChunksPerDocument());
        Map<String, Integer> perDocument = new LinkedHashMap<>();
        List<Citation> result = new ArrayList<>();
        for (Candidate candidate : ranked) {
            String documentKey = candidate.citation().source();
            int used = perDocument.getOrDefault(documentKey, 0);
            if (used >= maxPerDocument) {
                continue;
            }
            perDocument.put(documentKey, used + 1);
            result.add(candidate.citation());
            if (result.size() >= limit) {
                break;
            }
        }
        return result;
    }

    private String chunkKey(String source, String headingPathOrSnippet, int chunkIndex) {
        return source + "|" + (headingPathOrSnippet == null ? "" : headingPathOrSnippet) + "|" + chunkIndex;
    }

    private int chunkIndex(Metadata metadata) {
        if (metadata == null || !metadata.containsKey("chunkIndex")) {
            return 0;
        }
        try {
            Integer value = metadata.getInteger("chunkIndex");
            if (value != null) {
                return value;
            }
        } catch (Exception ignored) {
            // Fall through to string parsing for older metadata.
        }
        try {
            String raw = metadata.getString("chunkIndex");
            return raw == null ? 0 : Integer.parseInt(raw);
        } catch (Exception ex) {
            return 0;
        }
    }

    private List<String> tokenize(String text) {
        List<String> tokens = new ArrayList<>();
        if (!StringUtils.hasText(text)) {
            return tokens;
        }
        Matcher matcher = TEXT_TOKEN.matcher(text.toLowerCase(Locale.ROOT));
        while (matcher.find() && tokens.size() < MAX_QUERY_TOKENS) {
            String token = matcher.group();
            if (token.chars().allMatch(Character::isLetterOrDigit) && !containsHan(token)) {
                if (token.length() >= 2 && !STOP_TOKENS.contains(token)) {
                    tokens.add(token);
                }
                continue;
            }
            if (token.length() == 1) {
                continue;
            }
            for (int i = 0; i < token.length() - 1 && tokens.size() < MAX_QUERY_TOKENS; i++) {
                addToken(tokens, token.substring(i, i + 2));
            }
            if (token.length() <= 4) {
                addToken(tokens, token);
            }
        }
        return tokens;
    }

    private void addToken(List<String> tokens, String token) {
        if (!STOP_TOKENS.contains(token)) {
            tokens.add(token);
        }
    }

    private boolean containsHan(String value) {
        return value.codePoints().anyMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN);
    }

    private String truncate(String text, int maxLength) {
        return text.length() <= maxLength ? text : text.substring(0, maxLength) + "...";
    }

    private double round(double value) {
        return Math.round(value * 1000.0) / 1000.0;
    }

    public record KnowledgeSource(String docKey, String title, String contentMd, int version,
                                  String policyKey, int docVersion, LocalDate effectiveFrom,
                                  LocalDate effectiveTo, int priority) {

        public KnowledgeSource(String docKey, String title, String contentMd, int version) {
            this(docKey, title, contentMd, version, docKey, 1, null, null, 0);
        }
    }

    public record DocumentMetadata(String policyKey, int docVersion, LocalDate effectiveFrom,
                                   LocalDate effectiveTo, int priority) {
    }

    private record KnowledgeChunk(String source, String title, String headingPath, int chunkIndex,
                                  String text, Map<String, Integer> termFrequencies, int tokenCount,
                                  int docVersion, String policyKey, LocalDate effectiveFrom,
                                  LocalDate effectiveTo, int priority) {
    }

    private record IndexSnapshot(List<KnowledgeSource> documents, List<KnowledgeChunk> chunks,
                                 Map<String, Integer> documentFrequency, double averageChunkLength) {

        private static IndexSnapshot empty() {
            return new IndexSnapshot(List.of(), List.of(), Map.of(), 0);
        }
    }

    private record Candidate(String key, Citation citation, double score) {
    }
}
