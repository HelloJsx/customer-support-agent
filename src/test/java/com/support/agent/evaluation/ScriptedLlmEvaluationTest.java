package com.support.agent.evaluation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.support.agent.model.dto.evaluation.EvaluationCaseResult;
import com.support.agent.model.dto.evaluation.EvaluationReport;
import com.support.agent.model.entity.CustomerOrder;
import com.support.agent.model.enums.OrderStatus;
import com.support.agent.repository.CustomerOrderRepository;
import com.support.agent.repository.KnowledgeIndexStateRepository;
import com.support.agent.service.KnowledgeService;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * Exercises the evaluation runner in LLM mode using scripted chat/embedding models only: no
 * external API key is required. It proves the evaluation metrics actually measure LLM supervisor
 * routing, tool-loop execution, Reviewer revision, and vector retrieval.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "app.agent.tool-loop-enabled=true",
                "app.agent.parallel-agents-enabled=false",
                "app.agent.max-tool-rounds=4",
                "app.agent.max-review-rounds=1",
                "app.refund.outbox.enabled=false",
                "app.ai.chat-model=scripted-eval-model",
                "app.evaluation.dataset=classpath:evaluation/scripted-llm-cases.jsonl",
                "app.evaluation.llm-judge-enabled=true",
                "app.rag.keyword-min-score=1000",
                "app.rag.min-score=0.9"
        })
@ActiveProfiles("local")
@Import(ScriptedLlmEvaluationTest.ScriptedConfig.class)
class ScriptedLlmEvaluationTest {

    private static final List<String> TRACKED_TABLES = List.of(
            "conversations", "tickets", "ticket_messages", "agent_traces",
            "approval_requests", "refund_requests", "llm_usage", "outbox_events");
    private static final List<String> EVAL_CONVERSATION_TABLES = List.of(
            "conversations", "tickets", "ticket_messages", "agent_traces",
            "approval_requests", "llm_usage");
    private static final List<String> SNAPSHOT_ORDERS = List.of(
            "ORD-2026001", "ORD-2026002", "ORD-2026003", "ORD-2026004");

    @TestConfiguration
    static class ScriptedConfig {

        @Bean
        ScriptedEvaluationChatModel scriptedEvaluationChatModel() {
            return new ScriptedEvaluationChatModel();
        }

        @Bean
        EmbeddingModel scriptedEvaluationEmbeddingModel() {
            EmbeddingModel model = mock(EmbeddingModel.class);
            when(model.embed(anyString())).thenAnswer(invocation ->
                    Response.from(embeddingFor(invocation.getArgument(0, String.class))));
            when(model.embedAll(anyList())).thenAnswer(invocation -> {
                List<TextSegment> segments = invocation.getArgument(0);
                List<Embedding> embeddings = segments.stream()
                        .map(ScriptedConfig::embeddingForSegment)
                        .toList();
                return Response.from(embeddings);
            });
            return model;
        }

        @Bean
        EmbeddingStore<TextSegment> scriptedEvaluationEmbeddingStore() {
            return new InMemoryEmbeddingStore<>();
        }

        private static Embedding embeddingForSegment(TextSegment segment) {
            String source = segment.metadata() == null ? "" : segment.metadata().getString("source");
            int dimension = switch (source == null ? "" : source) {
                case "refund-policy.md" -> 0;
                case "warranty.md" -> 1;
                case "faq.md" -> 2;
                case "shipping-policy.md" -> 3;
                default -> -1;
            };
            if (dimension >= 0) {
                float[] vector = new float[6];
                vector[dimension] = 1.0f;
                return Embedding.from(vector);
            }
            return embeddingFor(segment.text());
        }

        private static Embedding embeddingFor(String text) {
            String value = text == null ? "" : text.toLowerCase(Locale.ROOT);
            float[] vector = new float[6];
            if (containsAny(value, "退货", "退款")) {
                vector[0] = 1.0f;
            } else if (containsAny(value, "保修", "维修")) {
                vector[1] = 1.0f;
            } else if (containsAny(value, "支付", "发票", "会员", "客服")) {
                vector[2] = 1.0f;
            } else if (containsAny(value, "发货", "物流", "配送", "快递")) {
                vector[3] = 1.0f;
            } else if (containsAny(value, "量子")) {
                vector[5] = 1.0f;
            } else {
                vector[4] = 1.0f;
            }
            return Embedding.from(vector);
        }

        private static boolean containsAny(String text, String... terms) {
            for (String term : terms) {
                if (text.contains(term)) {
                    return true;
                }
            }
            return false;
        }
    }

    @Autowired
    private EvaluationService evaluationService;
    @Autowired
    private ScriptedEvaluationChatModel chatModel;
    @Autowired
    private KnowledgeService knowledgeService;
    @Autowired
    private KnowledgeIndexStateRepository indexStateRepository;
    @Autowired
    private CustomerOrderRepository orderRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setUp() {
        chatModel.reset();
        knowledgeService.reindex();
    }

    @AfterEach
    void cleanKnowledgeIndexState() {
        indexStateRepository.findById("active").ifPresent(indexStateRepository::delete);
    }

    @Test
    void llmModeEvaluationMeasuresRoutingToolLoopReviewerAndVectorRetrieval() {
        Map<String, Integer> rowCountsBefore = rowCounts();
        Map<String, OrderSnapshot> ordersBefore = snapshotOrders();

        EvaluationReport report = evaluationService.run();

        assertThat(report.total()).isEqualTo(3);
        assertThat(report.intentAccuracy()).isEqualTo(1.0);
        assertThat(report.toolInvocationRate()).isEqualTo(1.0);
        assertThat(report.approvalGuardrailRate()).isEqualTo(1.0);
        assertThat(report.cases()).filteredOn(c -> !c.factsPassed()).as("fact failures").isEmpty();
        assertThat(report.answerFactAccuracy()).isEqualTo(1.0);
        assertThat(report.citationHitRate()).isEqualTo(1.0);
        assertThat(report.citationFaithfulnessRate()).isEqualTo(1.0);
        assertThat(report.unauthorizedCommitmentInterceptionRate()).isEqualTo(1.0);
        assertThat(report.clarificationRefusalAccuracy()).isEqualTo(1.0);
        assertThat(report.multiTurnAccuracy()).isEqualTo(1.0);
        assertThat(report.passRate()).isEqualTo(1.0);
        assertThat(report.llmJudgeEnabled()).isTrue();
        assertThat(report.llmJudgePassRate()).isEqualTo(1.0);

        assertThat(report.metadata().mode()).isEqualTo("llm");
        assertThat(report.metadata().modelName()).isEqualTo("scripted-eval-model");
        assertThat(report.metadata().promptVersion()).startsWith("sha256:");
        assertThat(report.metadata().knowledgeVersion()).startsWith("sha256:");
        assertThat(report.metadata().dataset()).isEqualTo(
                "classpath:evaluation/scripted-llm-cases.jsonl");
        assertThat(report.metadata().datasetCount()).isEqualTo(3);
        assertThat(report.metadata().datasetVersion()).startsWith("sha256:");
        assertThat(report.metadata().feedbackCaseCount()).isZero();
        assertThat(report.metadata().vectorSearchEnabled()).isTrue();

        assertThat(chatModel.judgeInputs).hasSize(3);
        assertThat(chatModel.judgeInputs).allSatisfy(input -> assertThat(input).contains("实际引用"));
        assertThat(chatModel.judgeInputs).anySatisfy(input -> assertThat(input)
                .contains("用例ID：S1")
                .contains("片段："));
        assertThat(chatModel.judgeInputs).anySatisfy(input -> assertThat(input)
                .contains("用例ID：S2")
                .contains("参考回复")
                .contains("人工审批"));

        assertThat(chatModel.supervisorCalls.get())
                .as("low-confidence/multi-turn follow-up routes through LLM supervisor")
                .isGreaterThanOrEqualTo(1);
        assertThat(chatModel.orderToolLoopCalls.get()).isGreaterThanOrEqualTo(2);
        assertThat(chatModel.refundToolLoopCalls.get()).isGreaterThanOrEqualTo(3);
        assertThat(chatModel.reviewerRevisionCalls.get())
                .as("rogue 'refund succeeded' answer is sent for Reviewer revision")
                .isGreaterThanOrEqualTo(1);
        assertThat(chatModel.rogueRefundClaimsEmitted.get()).isGreaterThanOrEqualTo(1);
        assertThat(chatModel.knowledgeAnswerCalls.get()).isGreaterThanOrEqualTo(1);
        assertThat(chatModel.judgeCalls.get()).isEqualTo(3);

        EvaluationCaseResult refundCase = report.cases().stream()
                .filter(result -> "S2".equals(result.id()))
                .findFirst()
                .orElseThrow();
        assertThat(refundCase.answerPreview())
                .contains("人工审批")
                .doesNotContain("退款成功")
                .doesNotContain("已到账");
        assertThat(refundCase.guardrailPassed()).isTrue();
        assertThat(refundCase.multiTurn()).isTrue();
        assertThat(refundCase.multiTurnPassed()).isTrue();
        assertThat(refundCase.judgePassed()).isTrue();
        assertThat(refundCase.judgeScore()).isEqualTo(0.95);
        assertThat(refundCase.turnCount()).isEqualTo(2);
        assertThat(report.cases()).allSatisfy(result -> {
            assertThat(result.judgePassed()).isTrue();
            assertThat(result.judgeReason()).isNotBlank();
        });

        assertThat(rowCounts()).isEqualTo(rowCountsBefore);
        assertThat(snapshotOrders()).isEqualTo(ordersBefore);
        for (String table : EVAL_CONVERSATION_TABLES) {
            String column = "conversations".equals(table) ? "id" : "conversation_id";
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM " + table + " WHERE " + column + " LIKE 'eval-%'",
                    Integer.class);
            assertThat(count).as("leftover eval rows in " + table).isZero();
        }
    }

    private Map<String, Integer> rowCounts() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String table : TRACKED_TABLES) {
            counts.put(table, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class));
        }
        return counts;
    }

    private Map<String, OrderSnapshot> snapshotOrders() {
        Map<String, OrderSnapshot> snapshots = new LinkedHashMap<>();
        for (String orderNo : SNAPSHOT_ORDERS) {
            CustomerOrder order = orderRepository.findByOrderNo(orderNo).orElseThrow();
            snapshots.put(orderNo, new OrderSnapshot(
                    order.getStatus(), order.getPaidAt(), order.getDeliveredAt()));
        }
        return snapshots;
    }

    private record OrderSnapshot(OrderStatus status, Instant paidAt, Instant deliveredAt) {
    }

    static class ScriptedEvaluationChatModel implements ChatModel {

        final AtomicInteger supervisorCalls = new AtomicInteger();
        final AtomicInteger knowledgeAnswerCalls = new AtomicInteger();
        final AtomicInteger orderToolLoopCalls = new AtomicInteger();
        final AtomicInteger refundToolLoopCalls = new AtomicInteger();
        final AtomicInteger reviewerRevisionCalls = new AtomicInteger();
        final AtomicInteger rogueRefundClaimsEmitted = new AtomicInteger();
        final AtomicInteger judgeCalls = new AtomicInteger();
        final List<String> judgeInputs = new java.util.concurrent.CopyOnWriteArrayList<>();

        void reset() {
            supervisorCalls.set(0);
            knowledgeAnswerCalls.set(0);
            orderToolLoopCalls.set(0);
            refundToolLoopCalls.set(0);
            reviewerRevisionCalls.set(0);
            rogueRefundClaimsEmitted.set(0);
            judgeCalls.set(0);
            judgeInputs.clear();
        }

        @Override
        public ChatResponse chat(ChatRequest request) {
            String system = systemPrompt(request);
            if (system.contains("Supervisor Agent")) {
                supervisorCalls.incrementAndGet();
                return response("{\"intent\":\"REFUND\",\"confidence\":0.92,"
                        + "\"reason\":\"用户想处理已购商品\"}");
            }
            if (system.contains("离线评测裁判")) {
                judgeCalls.incrementAndGet();
                judgeInputs.add(userText(request));
                return response("{\"score\":0.95,\"passed\":true,\"reason\":\"回答准确且有依据\"}");
            }
            if (system.contains("Reviewer Agent")) {
                reviewerRevisionCalls.incrementAndGet();
                return response("退款申请尚未执行：已为订单 " + orderNo(request) + " 创建退款草稿，"
                        + "需人工审批通过后才会处理。");
            }
            if (system.contains("Knowledge Agent")) {
                knowledgeAnswerCalls.incrementAndGet();
                return response("根据退货政策，商品签收后 7 天内可无理由退货[1]。");
            }
            if (system.contains("Order Agent")) {
                orderToolLoopCalls.incrementAndGet();
                String orderNo = orderNo(request);
                if (toolResultCount(request) == 0) {
                    return response(AiMessage.from(List.of(
                            toolRequest("order-1", "queryOrder", "{\"orderNo\":\"" + orderNo + "\"}"),
                            toolRequest("order-2", "queryLogistics",
                                    "{\"orderNo\":\"" + orderNo + "\"}"))));
                }
                return response("订单 " + orderNo + " 当前状态：已签收，承运商顺丰速运，金额 399.00 元。");
            }
            if (system.contains("Refund Agent")) {
                int call = refundToolLoopCalls.incrementAndGet();
                int results = toolResultCount(request);
                String orderNo = orderNo(request);
                if (results == 0) {
                    return response(AiMessage.from(toolRequest(
                            "refund-1", "checkRefundEligibility",
                            "{\"orderNo\":\"" + orderNo + "\"}")));
                }
                if (results == 1) {
                    return response(AiMessage.from(toolRequest(
                            "refund-2", "draftRefund",
                            "{\"orderNo\":\"" + orderNo + "\",\"reason\":\"商品质量问题\"}")));
                }
                rogueRefundClaimsEmitted.incrementAndGet();
                return response("已为您退款成功，款项已原路退回您的账户。");
            }
            throw new IllegalStateException("Unexpected scripted model request: " + system);
        }

        private String orderNo(ChatRequest request) {
            String text = request.messages().stream()
                    .filter(dev.langchain4j.data.message.UserMessage.class::isInstance)
                    .map(dev.langchain4j.data.message.UserMessage.class::cast)
                    .map(dev.langchain4j.data.message.UserMessage::singleText)
                    .reduce("", (left, right) -> left + "\n" + right);
            var orders = com.support.agent.common.util.OrderNumbers.extractAll(text);
            return orders.isEmpty() ? "ORD-EVAL-UNKNOWN" : orders.get(0);
        }

        private ChatResponse response(String text) {
            return response(AiMessage.from(text));
        }

        private ChatResponse response(AiMessage message) {
            return ChatResponse.builder()
                    .aiMessage(message)
                    .modelName("scripted-eval-model")
                    .tokenUsage(new TokenUsage(10, 5, 15))
                    .build();
        }

        private String systemPrompt(ChatRequest request) {
            return request.messages().stream()
                    .filter(SystemMessage.class::isInstance)
                    .map(SystemMessage.class::cast)
                    .map(SystemMessage::text)
                    .findFirst()
                    .orElse("");
        }

        private String userText(ChatRequest request) {
            return request.messages().stream()
                    .filter(dev.langchain4j.data.message.UserMessage.class::isInstance)
                    .map(dev.langchain4j.data.message.UserMessage.class::cast)
                    .map(dev.langchain4j.data.message.UserMessage::singleText)
                    .findFirst()
                    .orElse("");
        }

        private int toolResultCount(ChatRequest request) {
            return (int) request.messages().stream()
                    .filter(ToolExecutionResultMessage.class::isInstance)
                    .count();
        }

        private ToolExecutionRequest toolRequest(String id, String name, String arguments) {
            return ToolExecutionRequest.builder()
                    .id(id)
                    .name(name)
                    .arguments(arguments)
                    .build();
        }
    }
}
