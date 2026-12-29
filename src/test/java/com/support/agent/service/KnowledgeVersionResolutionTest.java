package com.support.agent.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.support.agent.common.observability.TraceSpans;
import com.support.agent.config.RagProperties;
import com.support.agent.model.dto.chat.Citation;
import com.support.agent.repository.KnowledgeIndexStateRepository;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingStore;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

@SuppressWarnings("unchecked")
class KnowledgeVersionResolutionTest {

    private static final Instant NOW = Instant.parse("2026-12-29T00:00:00Z");

    @Test
    void defaultsToLatestEffectiveVersion() throws Exception {
        KnowledgeService service = service(NOW,
                doc("price-protection-2025.md", "price-protection", 1,
                        LocalDate.of(2025, 1, 1), LocalDate.of(2026, 1, 1), 0, "价格保护期限为 7 天。"),
                doc("price-protection-2026.md", "price-protection", 2,
                        LocalDate.of(2026, 1, 1), null, 0, "价格保护期限为 15 天。"));

        assertThat(sources(service.search("价格保护期限是多久", 4)))
                .containsExactly("price-protection-2026.md");
    }

    @Test
    void explicitHistoricalYearSelectsVersionEffectiveThen() throws Exception {
        KnowledgeService service = service(NOW,
                doc("price-protection-2025.md", "price-protection", 1,
                        LocalDate.of(2025, 1, 1), LocalDate.of(2026, 1, 1), 0, "价格保护期限为 7 天。"),
                doc("price-protection-2026.md", "price-protection", 2,
                        LocalDate.of(2026, 1, 1), null, 0, "价格保护期限为 15 天。"));

        assertThat(sources(service.search("2025年价格保护政策是什么", 4)))
                .containsExactly("price-protection-2025.md");
    }

    @Test
    void futureDatedVersionIsExcluded() throws Exception {
        KnowledgeService service = service(NOW,
                doc("price-protection-2026.md", "price-protection", 2,
                        LocalDate.of(2026, 1, 1), null, 0, "价格保护期限为 15 天。"),
                doc("price-protection-2099.md", "price-protection", 3,
                        LocalDate.of(2099, 1, 1), null, 0, "价格保护期限为 30 天。"));

        assertThat(sources(service.search("价格保护期限是多久", 4)))
                .containsExactly("price-protection-2026.md");
    }

    @Test
    void priorityWinsWithinSameEffectiveWindow() throws Exception {
        KnowledgeService service = service(NOW,
                doc("installation-service.md", "installation-policy", 1,
                        LocalDate.of(2025, 1, 1), null, 10, "上门安装收费标准为 80 元。"),
                doc("installation-qa.md", "installation-policy", 1,
                        LocalDate.of(2025, 1, 1), null, 0, "上门安装收费标准为 120 元。"));

        assertThat(sources(service.search("上门安装收费标准是什么", 4)))
                .containsExactly("installation-service.md");
    }

    @Test
    void tieBreakersPreferNewerEffectiveFromThenHigherVersionThenDocKey() throws Exception {
        KnowledgeService newer = service(NOW,
                doc("fam-a.md", "fam-newer", 1, LocalDate.of(2025, 1, 1), null, 0, "并列条款代号 TIE-A。"),
                doc("fam-b.md", "fam-newer", 1, LocalDate.of(2025, 6, 1), null, 0, "并列条款代号 TIE-A。"));
        assertThat(sources(newer.search("并列条款代号", 4))).containsExactly("fam-b.md");

        KnowledgeService higherVersion = service(NOW,
                doc("ver-a.md", "fam-ver", 1, LocalDate.of(2025, 1, 1), null, 0, "并列条款代号 TIE-A。"),
                doc("ver-b.md", "fam-ver", 2, LocalDate.of(2025, 1, 1), null, 0, "并列条款代号 TIE-A。"));
        assertThat(sources(higherVersion.search("并列条款代号", 4))).containsExactly("ver-b.md");

        KnowledgeService docKey = service(NOW,
                doc("key-b.md", "fam-key", 1, LocalDate.of(2025, 1, 1), null, 0, "并列条款代号 TIE-A。"),
                doc("key-a.md", "fam-key", 1, LocalDate.of(2025, 1, 1), null, 0, "并列条款代号 TIE-A。"));
        assertThat(sources(docKey.search("并列条款代号", 4))).containsExactly("key-a.md");
    }

    @Test
    void effectiveBoundariesAreFromInclusiveToExclusive() throws Exception {
        List<KnowledgeService.KnowledgeSource> docs = List.of(
                doc("pp-old.md", "price-protection", 1, LocalDate.of(2025, 1, 1),
                        LocalDate.of(2026, 1, 1), 0, "价格保护期限为 7 天。"),
                doc("pp-new.md", "price-protection", 2, LocalDate.of(2026, 1, 1),
                        null, 0, "价格保护期限为 15 天。"));
        KnowledgeService atBoundary = service(Instant.parse("2025-12-31T16:00:00Z"),
                docs.toArray(new KnowledgeService.KnowledgeSource[0]));
        assertThat(sources(atBoundary.search("价格保护期限是多久", 4))).containsExactly("pp-new.md");

        KnowledgeService beforeBoundary = service(Instant.parse("2025-12-31T15:59:59Z"),
                docs.toArray(new KnowledgeService.KnowledgeSource[0]));
        assertThat(sources(beforeBoundary.search("价格保护期限是多久", 4))).containsExactly("pp-old.md");
    }

    @Test
    void returnsNoCitationsWhenNoVersionIsEffectiveAtReferenceDate() throws Exception {
        KnowledgeService service = service(NOW,
                doc("pp-old.md", "price-protection", 1, LocalDate.of(2024, 1, 1),
                        LocalDate.of(2025, 1, 1), 0, "价格保护期限为 7 天。"));

        assertThat(service.search("价格保护期限是多久", 4)).isEmpty();
    }

    @Test
    void previewSearchIgnoresEffectiveWindow() throws Exception {
        KnowledgeService service = service(NOW);
        KnowledgeService.KnowledgeSource expired = doc("pp-old.md", "price-protection", 1,
                LocalDate.of(2024, 1, 1), LocalDate.of(2025, 1, 1), 0, "价格保护期限为 7 天。");

        assertThat(sources(service.searchDocuments(List.of(expired), "价格保护期限是多久", 4)))
                .containsExactly("pp-old.md");
    }

    @Test
    void lowerVersionsInSameFamilyAreExcludedFromResults() throws Exception {
        List<KnowledgeService.KnowledgeSource> docs = new java.util.ArrayList<>();
        for (int i = 0; i < 20; i++) {
            docs.add(doc("noise-" + i + ".md", "price-protection", 1, LocalDate.of(2026, 1, 1),
                    null, 0, "价格保护期限为 6 天，价格保护规则说明。"));
        }
        docs.add(doc("pp-current.md", "price-protection", 2, LocalDate.of(2026, 1, 1),
                null, 0, "价格保护期限为 15 天。"));
        KnowledgeService service = service(NOW, docs.toArray(new KnowledgeService.KnowledgeSource[0]));

        assertThat(sources(service.search("价格保护期限是多久", 4))).containsExactly("pp-current.md");
    }

    private static List<String> sources(List<Citation> citations) {
        return citations.stream().map(Citation::source).toList();
    }

    private static KnowledgeService service(Instant now, KnowledgeService.KnowledgeSource... sources) throws Exception {
        RagProperties properties = new RagProperties();
        // Synthetic corpora have one active chunk, so active-corpus IDF yields BM25 scores around
        // 1.4; lower the absolute threshold so these tests isolate version resolution, not scoring.
        properties.setKeywordMinScore(1.0);
        ObjectProvider<EmbeddingModel> modelProvider = mock(ObjectProvider.class);
        ObjectProvider<EmbeddingStore<TextSegment>> storeProvider = mock(ObjectProvider.class);
        KnowledgeService service = new KnowledgeService(properties, modelProvider, storeProvider,
                mock(KnowledgeIndexStateRepository.class), TraceSpans.noop(),
                Clock.fixed(now, ZoneOffset.UTC));
        service.refreshDocuments(List.of(sources));
        return service;
    }

    private static KnowledgeService.KnowledgeSource doc(String docKey, String policyKey, int docVersion,
                                                         LocalDate from, LocalDate to, int priority, String fact) {
        String content = "# " + docKey + "\n\n## 条款\n\n" + fact;
        return new KnowledgeService.KnowledgeSource(docKey, docKey, content, 1, policyKey, docVersion,
                from, to, priority);
    }
}
