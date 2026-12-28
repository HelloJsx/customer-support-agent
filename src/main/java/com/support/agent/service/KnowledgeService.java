package com.support.agent.service;

import com.support.agent.common.exception.BusinessException;
import com.support.agent.common.exception.ErrorCode;
import com.support.agent.config.RagProperties;
import com.support.agent.model.dto.chat.Citation;
import com.support.agent.model.dto.knowledge.ReindexResult;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingMatch;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingStore;
import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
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
 */
@Service
@RequiredArgsConstructor
public class KnowledgeService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeService.class);
    private static final Pattern TEXT_TOKEN = Pattern.compile("[\\p{IsHan}]+|[a-zA-Z0-9]{2,}");
    private static final Set<String> STOP_TOKENS = Set.of(
            "怎么", "什么", "如何", "多久", "是否", "可以", "我们", "你们", "他们",
            "请问", "一下", "这个", "那个", "哪些", "哪个", "多少", "为什么", "时候");
    private static final int MAX_SNIPPET_LENGTH = 1000;
    private static final int MAX_QUERY_TOKENS = 120;

    private final RagProperties properties;
    private final ObjectProvider<EmbeddingModel> embeddingModelProvider;
    private final ObjectProvider<EmbeddingStore<TextSegment>> embeddingStoreProvider;
    private final List<KnowledgeDoc> documents = new ArrayList<>();
    private final List<KnowledgeChunk> chunks = new ArrayList<>();
    private final Map<String, Integer> documentFrequency = new HashMap<>();
    private double averageChunkLength = 0;

    @PostConstruct
    void loadDocuments() throws IOException {
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        Resource[] resources = resolver.getResources("classpath*:" + properties.getKnowledgePath() + "/*.md");
        for (Resource resource : resources) {
            try (InputStream in = resource.getInputStream()) {
                String content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                String filename = resource.getFilename() == null ? "unknown.md" : resource.getFilename();
                documents.add(new KnowledgeDoc(filename, extractTitle(content, filename), content));
            }
        }
        buildIndex();
        log.info("Loaded {} knowledge documents ({} heading chunks)", documents.size(), chunks.size());
    }

    private void buildIndex() {
        chunks.clear();
        documentFrequency.clear();
        int totalLength = 0;
        for (KnowledgeDoc doc : documents) {
            for (KnowledgeChunker.Chunk chunk : KnowledgeChunker.chunk(doc.source(), doc.title(), doc.content())) {
                List<String> tokens = tokenize(chunk.headingPath() + " " + chunk.text());
                Map<String, Integer> termFrequencies = new LinkedHashMap<>();
                for (String token : tokens) {
                    termFrequencies.merge(token, 1, Integer::sum);
                }
                chunks.add(new KnowledgeChunk(
                        chunk.source(), chunk.title(), chunk.headingPath(), chunk.chunkIndex(),
                        chunk.text(), termFrequencies, tokens.size()));
                for (String token : termFrequencies.keySet()) {
                    documentFrequency.merge(token, 1, Integer::sum);
                }
                totalLength += tokens.size();
            }
        }
        averageChunkLength = chunks.isEmpty() ? 0 : (double) totalLength / chunks.size();
    }

    public List<Citation> search(String query, Integer topK) {
        if (!StringUtils.hasText(query)) {
            return List.of();
        }
        int limit = topK == null ? properties.getTopK() : Math.max(1, topK);
        List<Candidate> keyword = keywordCandidates(query);
        List<Candidate> vector = vectorCandidates(query, limit);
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

    public ReindexResult reindex() {
        EmbeddingModel embeddingModel = embeddingModelProvider.getIfAvailable();
        EmbeddingStore<TextSegment> embeddingStore = embeddingStoreProvider.getIfAvailable();
        if (embeddingModel == null || embeddingStore == null) {
            throw new BusinessException(ErrorCode.INVALID_STATE,
                    "向量检索未启用，请配置 AI_ENABLED=true 且 RAG_VECTOR_STORE=pgvector");
        }

        List<TextSegment> segments = new ArrayList<>();
        for (KnowledgeChunk chunk : chunks) {
            Metadata metadata = new Metadata()
                    .put("source", chunk.source())
                    .put("title", chunk.title())
                    .put("headingPath", chunk.headingPath())
                    .put("chunkIndex", chunk.chunkIndex());
            segments.add(TextSegment.from(chunk.text(), metadata));
        }
        if (segments.isEmpty()) {
            return new ReindexResult(documents.size(), 0, Instant.now());
        }

        List<Embedding> embeddings = embeddingModel.embedAll(segments).content();
        embeddingStore.removeAll();
        embeddingStore.addAll(embeddings, segments);
        log.info("Indexed {} knowledge segments from {} documents", segments.size(), documents.size());
        return new ReindexResult(documents.size(), segments.size(), Instant.now());
    }

    private List<Candidate> keywordCandidates(String query) {
        Set<String> queryTokens = new LinkedHashSet<>(tokenize(query));
        if (queryTokens.isEmpty() || chunks.isEmpty()) {
            return List.of();
        }
        double minScore = properties.getKeywordMinScore();
        List<Candidate> candidates = new ArrayList<>();
        for (KnowledgeChunk chunk : chunks) {
            double score = bm25(queryTokens, chunk);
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

    private double bm25(Set<String> queryTokens, KnowledgeChunk chunk) {
        if (chunk.tokenCount() == 0 || chunks.isEmpty()) {
            return 0;
        }
        double k1 = 1.2;
        double b = 0.75;
        double avgLength = Math.max(1.0, averageChunkLength);
        int corpusSize = chunks.size();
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

    private List<Candidate> vectorCandidates(String query, int limit) {
        EmbeddingModel embeddingModel = embeddingModelProvider.getIfAvailable();
        EmbeddingStore<TextSegment> embeddingStore = embeddingStoreProvider.getIfAvailable();
        if (embeddingModel == null || embeddingStore == null) {
            return List.of();
        }
        try {
            Embedding queryEmbedding = embeddingModel.embed(query).content();
            EmbeddingSearchRequest request = EmbeddingSearchRequest.builder()
                    .queryEmbedding(queryEmbedding)
                    .maxResults(Math.max(limit * 4, limit))
                    .minScore(properties.getMinScore())
                    .build();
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
                candidates.add(new Candidate(key, citation, match.score()));
            }
            candidates.sort(Comparator.comparingDouble(Candidate::score).reversed()
                    .thenComparing(candidate -> candidate.citation().source())
                    .thenComparingInt(candidate -> candidate.citation().chunkIndex()));
            return candidates;
        } catch (Exception ex) {
            log.warn("Vector search failed, falling back to BM25 keyword search: {}", ex.getMessage());
            return List.of();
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

    private String extractTitle(String content, String filename) {
        for (String line : content.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("# ")) {
                return trimmed.substring(2).trim();
            }
        }
        return filename.replace(".md", "");
    }

    private String truncate(String text, int maxLength) {
        return text.length() <= maxLength ? text : text.substring(0, maxLength) + "...";
    }

    private double round(double value) {
        return Math.round(value * 1000.0) / 1000.0;
    }

    private record KnowledgeDoc(String source, String title, String content) {
    }

    private record KnowledgeChunk(String source, String title, String headingPath, int chunkIndex,
                                  String text, Map<String, Integer> termFrequencies, int tokenCount) {
    }

    private record Candidate(String key, Citation citation, double score) {
    }
}
