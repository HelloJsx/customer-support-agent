package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.support.agent.model.dto.chat.Citation;
import com.support.agent.model.entity.KnowledgeDocument;
import com.support.agent.model.enums.KnowledgeDocumentStatus;
import com.support.agent.repository.KnowledgeDocumentRepository;
import com.support.agent.service.KnowledgeService;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "app.refund.outbox.enabled=false")
@ActiveProfiles("local")
class KnowledgeVersionCatalogIntegrationTest {

    @Autowired
    private KnowledgeDocumentRepository documentRepository;
    @Autowired
    private KnowledgeService knowledgeService;

    @Test
    void seedsVersionFamiliesWithExpectedMetadata() {
        KnowledgeDocument current = documentRepository.findByDocKey("price-protection-2026.md").orElseThrow();
        assertThat(current.getStatus()).isEqualTo(KnowledgeDocumentStatus.PUBLISHED);
        assertThat(current.getPolicyKey()).isEqualTo("price-protection");
        assertThat(current.getDocVersion()).isEqualTo(2);
        assertThat(current.getEffectiveFrom()).isEqualTo(LocalDate.of(2026, 1, 1));
        assertThat(current.getEffectiveTo()).isNull();

        KnowledgeDocument future = documentRepository.findByDocKey("price-protection-2099.md").orElseThrow();
        assertThat(future.getEffectiveFrom()).isEqualTo(LocalDate.of(2099, 1, 1));
        KnowledgeDocument priority = documentRepository.findByDocKey("installation-service.md").orElseThrow();
        assertThat(priority.getPriority()).isEqualTo(10);
    }

    @Test
    void defaultSearchUsesLatestEffectiveVersion() {
        List<Citation> citations = knowledgeService.search("价格保护期限是多久", 4);

        assertThat(citations).extracting(Citation::source)
                .contains("price-protection-2026.md")
                .doesNotContain("price-protection-2025.md", "price-protection-2099.md");
    }

    @Test
    void historicalQueryUsesVersionEffectiveAtThatDate() {
        List<Citation> citations = knowledgeService.search("2025年价格保护政策是什么", 4);

        assertThat(citations).extracting(Citation::source)
                .contains("price-protection-2025.md")
                .doesNotContain("price-protection-2026.md", "price-protection-2099.md");
    }

    @Test
    void seedsStandaloneTopicDocumentsAndFindsThem() {
        assertThat(documentRepository.count()).isGreaterThanOrEqualTo(39);
        KnowledgeDocument standalone = documentRepository.findByDocKey("recycling-program.md").orElseThrow();
        assertThat(standalone.getPolicyKey()).isEqualTo("recycling-program.md");
        assertThat(standalone.getDocVersion()).isEqualTo(1);

        assertThat(knowledgeService.search("环保回收旧机补贴是什么", 4))
                .extracting(Citation::source).contains("recycling-program.md");
        assertThat(knowledgeService.search("账户注销冷静期是多久", 4))
                .extracting(Citation::source).contains("account-deletion.md");
    }

    @Test
    void priorityConflictSelectsHigherPriorityDocument() {
        List<Citation> citations = knowledgeService.search("上门安装收费标准是什么", 4);

        assertThat(citations).extracting(Citation::source)
                .contains("installation-service.md")
                .doesNotContain("installation-qa.md");
    }
}
