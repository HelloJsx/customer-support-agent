package com.support.agent.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import com.support.agent.config.PromptLoader;
import com.support.agent.model.dto.chat.Citation;
import com.support.agent.model.enums.AgentType;
import com.support.agent.model.enums.Intent;
import com.support.agent.service.KnowledgeService;
import com.support.agent.service.LlmClient;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class KnowledgeAgentCitationTest {

    @Mock
    private KnowledgeService knowledgeService;
    @Mock
    private LlmClient llmClient;
    @Mock
    private PromptLoader promptLoader;

    private KnowledgeAgent agent;

    @BeforeEach
    void setUp() {
        agent = new KnowledgeAgent(knowledgeService, llmClient, promptLoader);
    }

    @Test
    void keepsOnlyCitationsReferencedByModelAnswerAndRenumbersMarkers() {
        Citation first = citation("refund-policy.md", "7 天无理由", 0.9, "退款与退货政策 > 7 天无理由退货", 0);
        Citation second = citation("refund-policy.md", "1 到 3 个工作日到账", 0.85, "退款与退货政策 > 退款到账时间", 2);
        Citation third = citation("faq.md", "发票开具", 0.8, "常见问题 > 发票开具", 3);
        stubLlmAnswer("退款多久到账？", List.of(first, second, third),
                "审批通过后一般 1 到 3 个工作日到账[2]，发票问题另见[3]。");

        AgentResponse response = agent.handle(context("退款多久到账？"));

        assertThat(response.citations()).containsExactly(second, third);
        assertThat(response.content())
                .contains("[1]")
                .contains("[2]")
                .doesNotContain("[3]");
    }

    @Test
    void stripsOutOfRangeCitationMarkers() {
        Citation first = citation("refund-policy.md", "1 到 3 个工作日到账", 0.9, "退款与退货政策 > 退款到账时间", 2);
        stubLlmAnswer("退款多久到账？", List.of(first),
                "退款到账时间见[1]，另见编造的[9]。");

        AgentResponse response = agent.handle(context("退款多久到账？"));

        assertThat(response.citations()).containsExactly(first);
        assertThat(response.content()).contains("[1]").doesNotContain("[9]");
    }

    @Test
    void clearsCitationsWhenModelSaysKnowledgeBaseHasNoAnswer() {
        Citation first = citation("faq.md", "发票开具", 0.5, "常见问题 > 发票开具", 3);
        stubLlmAnswer("火星保修政策是什么？", List.of(first),
                "知识库暂无相关说明，建议转人工客服确认。");

        AgentResponse response = agent.handle(context("火星保修政策是什么？"));

        assertThat(response.citations()).isEmpty();
        assertThat(response.content()).contains("转人工");
    }

    @Test
    void returnsNoCitationsWhenModelAnswerReferencesNoRetrievedChunk() {
        Citation first = citation("refund-policy.md", "7 天无理由", 0.9, "退款与退货政策 > 7 天无理由退货", 0);
        stubLlmAnswer("退款政策是什么？", List.of(first), "签收后 7 天内可以申请无理由退货。");

        AgentResponse response = agent.handle(context("退款政策是什么？"));

        assertThat(response.citations()).isEmpty();
        assertThat(response.content()).doesNotContain("[");
    }

    @Test
    void extractiveFallbackKeepsAllReferencedCitations() {
        Citation first = citation("refund-policy.md", "7 天无理由", 0.9, "退款与退货政策 > 7 天无理由退货", 0);
        Citation second = citation("faq.md", "发票开具", 0.8, "常见问题 > 发票开具", 3);
        when(knowledgeService.search("退货和发票政策", 4)).thenReturn(List.of(first, second));
        when(llmClient.available()).thenReturn(false);

        AgentResponse response = agent.handle(context("退货和发票政策"));

        assertThat(response.citations()).containsExactly(first, second);
        assertThat(response.content()).contains("参考资料：[1]").contains("[2]");
    }

    @Test
    void includesDocumentVersionMetadataInLlmContext() {
        Citation first = citation("price-protection-2026.md", "价格保护期限为 15 天", 0.9,
                "价格保护政策 > 价保期限", 1);
        when(knowledgeService.search("价格保护期限是多久", 4)).thenReturn(List.of(first));
        when(knowledgeService.documentMetadata("price-protection-2026.md")).thenReturn(Optional.of(
                new KnowledgeService.DocumentMetadata("price-protection", 2,
                        java.time.LocalDate.of(2026, 1, 1), null, 0)));
        when(llmClient.available()).thenReturn(true);
        when(promptLoader.get("knowledge")).thenReturn("knowledge-prompt");
        ArgumentCaptor<String> systemPrompt = ArgumentCaptor.forClass(String.class);
        when(llmClient.complete(eq("KNOWLEDGE"), systemPrompt.capture(), anyList()))
                .thenReturn(Optional.of("价格保护期限为 15 天[1]。"));

        AgentResponse response = agent.handle(context("价格保护期限是多久"));

        assertThat(response.content()).contains("[1]");
        assertThat(systemPrompt.getValue())
                .contains("政策族：price-protection")
                .contains("版本：2")
                .contains("生效期：2026-01-01 起");
    }

    private void stubLlmAnswer(String question, List<Citation> citations, String answer) {
        when(knowledgeService.search(question, 4)).thenReturn(citations);
        when(llmClient.available()).thenReturn(true);
        when(promptLoader.get("knowledge")).thenReturn("knowledge-prompt");
        when(llmClient.complete(eq("KNOWLEDGE"), anyString(), anyList()))
                .thenReturn(Optional.of(answer));
    }

    private Citation citation(String source, String snippet, double score, String headingPath, int chunkIndex) {
        return new Citation(source, "标题", snippet, score, headingPath, chunkIndex);
    }

    private AgentContext context(String message) {
        return AgentContext.builder()
                .conversationId("conv-1")
                .customerNo("CUST-001")
                .userMessage(message)
                .intent(Intent.KNOWLEDGE)
                .ticketId(UUID.randomUUID())
                .ticketNo("T-1")
                .history(List.of())
                .build();
    }
}
