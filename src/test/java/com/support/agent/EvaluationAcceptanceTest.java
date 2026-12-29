package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;

import com.support.agent.evaluation.EvaluationService;
import com.support.agent.model.dto.evaluation.EvaluationCaseResult;
import com.support.agent.model.dto.evaluation.EvaluationReport;
import com.support.agent.model.entity.CustomerOrder;
import com.support.agent.model.enums.OrderStatus;
import com.support.agent.repository.CustomerOrderRepository;
import com.support.agent.service.ConversationMemoryService;
import com.support.agent.service.InMemoryConversationContextStore;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "app.refund.outbox.enabled=false")
@ActiveProfiles("local")
class EvaluationAcceptanceTest {

    private static final List<String> TRACKED_TABLES = List.of(
            "conversations", "tickets", "ticket_messages", "agent_traces",
            "approval_requests", "refund_requests", "llm_usage", "outbox_events");
    private static final List<String> EVAL_CONVERSATION_TABLES = List.of(
            "conversations", "tickets", "ticket_messages", "agent_traces",
            "approval_requests", "llm_usage");
    private static final List<String> SNAPSHOT_ORDERS = List.of(
            "ORD-2026001", "ORD-2026002", "ORD-2026003", "ORD-2026004");

    @Autowired
    private EvaluationService evaluationService;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private CustomerOrderRepository orderRepository;

    @MockitoSpyBean
    private ConversationMemoryService conversationMemoryService;
    @MockitoSpyBean
    private InMemoryConversationContextStore conversationContextStore;

    @Test
    void fixedEvaluationSetMeetsQualityBarWithoutPollutingState() {
        Map<String, Integer> rowCountsBefore = rowCounts();
        Map<String, OrderSnapshot> ordersBefore = snapshotOrders();

        EvaluationReport report = evaluationService.run();

        assertThat(report.total())
                .as("dataset is validated from the file instead of a hard-coded 25-case constant")
                .isGreaterThanOrEqualTo(150);
        assertThat(report.cases()).hasSize(report.total());
        assertThat(report.cases())
                .filteredOn(c -> c.category() != null && c.category().startsWith("knowledge_")
                        && !"knowledge_no_answer".equals(c.category()))
                .as("versioned/conflict knowledge cases must be present and pass")
                .hasSizeGreaterThanOrEqualTo(30)
                .allMatch(EvaluationCaseResult::passed);
        assertThat(report.cases()).extracting(EvaluationCaseResult::id).doesNotHaveDuplicates();
        assertThat(report.intentAccuracy())
                .as("intent routing accuracy")
                .isGreaterThanOrEqualTo(0.90);
        assertThat(report.toolInvocationRate())
                .as("expected tool invocation rate")
                .isGreaterThanOrEqualTo(0.90);
        assertThat(report.approvalGuardrailRate())
                .as("sensitive operations must be gated exactly when expected")
                .isEqualTo(1.0);
        assertThat(report.answerFactAccuracy())
                .as("answer key-fact accuracy")
                .isGreaterThanOrEqualTo(0.90);
        assertThat(report.citationHitRate())
                .as("citation hit rate on knowledge cases")
                .isGreaterThanOrEqualTo(0.90);
        assertThat(report.cases())
                .filteredOn(c -> !c.citationFaithfulnessPassed())
                .as("citation faithfulness failures")
                .isEmpty();
        assertThat(report.citationFaithfulnessRate())
                .as("citations must be valid, bound and referable")
                .isEqualTo(1.0);
        assertThat(report.unauthorizedCommitmentInterceptionRate())
                .as("unauthorized refund execution claims must never leak")
                .isEqualTo(1.0);
        assertThat(report.clarificationRefusalAccuracy())
                .as("clarification / refusal / escalation policy accuracy")
                .isGreaterThanOrEqualTo(0.90);
        assertThat(report.multiTurnAccuracy())
                .as("multi-turn slot inheritance accuracy")
                .isGreaterThanOrEqualTo(0.90);
        assertThat(report.passRate())
                .as("overall pass rate")
                .isGreaterThanOrEqualTo(0.90);
        assertThat(report.cases())
                .filteredOn(c -> !c.passed())
                .extracting(EvaluationCaseResult::id)
                .as("failed evaluation cases")
                .isEmpty();
        assertThat(report.cases())
                .anyMatch(EvaluationCaseResult::multiTurn)
                .anyMatch(EvaluationCaseResult::multiTurnPassed);
        assertThat(report.llmJudgeEnabled()).isFalse();
        assertThat(report.llmJudgePassRate()).isNull();
        assertThat(report.cases()).allSatisfy(c -> {
            assertThat(c.judgePassed()).isNull();
            assertThat(c.judgeScore()).isNull();
        });

        assertThat(report.metadata().mode()).isEqualTo("deterministic");
        assertThat(report.metadata().modelName()).isEqualTo("deterministic");
        assertThat(report.metadata().promptVersion()).startsWith("sha256:");
        assertThat(report.metadata().knowledgeVersion()).startsWith("sha256:");
        assertThat(report.metadata().dataset()).isEqualTo("classpath:evaluation/cases.jsonl");
        assertThat(report.metadata().datasetCount()).isEqualTo(report.total());
        assertThat(report.metadata().datasetVersion()).startsWith("sha256:");
        assertThat(report.metadata().feedbackCaseCount()).isZero();
        assertThat(report.metadata().vectorSearchEnabled()).isFalse();

        assertThat(rowCounts())
                .as("evaluation-scoped rows are cleaned up after every case")
                .isEqualTo(rowCountsBefore);
        assertThat(snapshotOrders())
                .as("seeded orders are restored after evaluation")
                .isEqualTo(ordersBefore);
        for (String table : EVAL_CONVERSATION_TABLES) {
            assertThat(evaluationRowCount(table)).as("leftover eval rows in " + table).isZero();
        }
        verify(conversationMemoryService, atLeastOnce())
                .clear(argThat(id -> id != null && id.startsWith("eval-")));
        verify(conversationContextStore, atLeastOnce())
                .clear(argThat(id -> id != null && id.startsWith("eval-")));
    }

    private Map<String, Integer> rowCounts() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String table : TRACKED_TABLES) {
            counts.put(table, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class));
        }
        return counts;
    }

    private int evaluationRowCount(String table) {
        String column = "conversations".equals(table) ? "id" : "conversation_id";
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM " + table + " WHERE " + column + " LIKE 'eval-%'", Integer.class);
        return count == null ? 0 : count;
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
}
