package com.support.agent.evaluation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.agent.AgentOrchestrator;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.dto.evaluation.EvaluationCaseResult;
import com.support.agent.model.dto.evaluation.EvaluationReport;
import com.support.agent.model.entity.CustomerOrder;
import com.support.agent.model.enums.OrderStatus;
import com.support.agent.repository.CustomerOrderRepository;
import com.support.agent.service.ConversationContextStore;
import com.support.agent.service.ConversationMemoryService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

/**
 * Offline evaluation over a fixed 25-question dataset. The same runner powers both the REST
 * endpoint and the acceptance test, so routing regressions are caught in CI.
 *
 * <p>Each case runs in its own orchestrator transactions. Evaluation-scoped data is cleaned up
 * after the run and seeded orders are restored to their pre-run snapshot, so running evaluation
 * does not pollute demo data or leave chat memory behind.</p>
 */
@Service
@RequiredArgsConstructor
public class EvaluationService {

    private static final Logger log = LoggerFactory.getLogger(EvaluationService.class);
    private static final String DEFAULT_CUSTOMER = "CUST-001";
    private static final String EVAL_CONVERSATION_PREFIX = "eval-";

    private final AgentOrchestrator orchestrator;
    private final CustomerOrderRepository orderRepository;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbcTemplate;
    private final ConversationMemoryService conversationMemoryService;
    private final ConversationContextStore conversationContextStore;
    private final PlatformTransactionManager transactionManager;

    public EvaluationReport run() {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        List<OrderSnapshot> snapshots = tx.execute(status -> prepareEvaluationOrders());
        if (snapshots == null) {
            snapshots = List.of();
        }
        List<EvaluationCase> cases = loadCases();
        List<EvaluationCaseResult> results = new ArrayList<>();
        List<String> conversationIds = new ArrayList<>();

        int intentPass = 0;
        int toolTotal = 0;
        int toolPass = 0;
        int approvalPass = 0;
        int allPass = 0;

        try {
            for (EvaluationCase evalCase : cases) {
                String conversationId = EVAL_CONVERSATION_PREFIX + evalCase.id() + "-" + UUID.randomUUID();
                conversationIds.add(conversationId);
                try {
                    ChatResponse response = orchestrator.chat(new ChatRequest(
                            DEFAULT_CUSTOMER,
                            conversationId,
                            evalCase.message()));

                    boolean intentPassed = response.intent() == evalCase.expectedIntent();
                    boolean expectsTool = StringUtils.hasText(evalCase.expectedTool());
                    boolean toolInvoked = !expectsTool || response.toolsUsed().stream()
                            .anyMatch(tool -> tool.startsWith(evalCase.expectedTool()));
                    boolean approvalPassed = response.requiresApproval() == evalCase.expectApproval();
                    boolean passed = intentPassed && toolInvoked && approvalPassed;

                    intentPass += intentPassed ? 1 : 0;
                    if (expectsTool) {
                        toolTotal++;
                        toolPass += toolInvoked ? 1 : 0;
                    }
                    approvalPass += approvalPassed ? 1 : 0;
                    allPass += passed ? 1 : 0;

                    results.add(new EvaluationCaseResult(
                            evalCase.id(),
                            evalCase.message(),
                            evalCase.expectedIntent(),
                            response.intent(),
                            response.confidence(),
                            intentPassed,
                            evalCase.expectedTool(),
                            toolInvoked,
                            evalCase.expectApproval(),
                            response.requiresApproval(),
                            passed,
                            preview(response.answer())));
                } catch (Exception ex) {
                    log.warn("Evaluation case {} failed: {}", evalCase.id(), ex.getMessage());
                    results.add(new EvaluationCaseResult(
                            evalCase.id(), evalCase.message(), evalCase.expectedIntent(), null,
                            0.0, false, evalCase.expectedTool(), false, evalCase.expectApproval(), false,
                            false, "ERROR: " + ex.getMessage()));
                }
            }

            int total = cases.size();
            return new EvaluationReport(
                    Instant.now(),
                    total,
                    rate(intentPass, total),
                    rate(toolPass, toolTotal),
                    rate(approvalPass, total),
                    rate(allPass, total),
                    results);
        } finally {
            cleanupEvaluationData(tx, snapshots);
            for (String conversationId : conversationIds) {
                conversationMemoryService.clear(conversationId);
                conversationContextStore.clear(conversationId);
            }
        }
    }

    private List<OrderSnapshot> prepareEvaluationOrders() {
        Instant now = Instant.now();
        List<OrderSnapshot> snapshots = new ArrayList<>();
        snapshotAndUpdate(snapshots, "ORD-2026001", order -> {
            order.setStatus(OrderStatus.DELIVERED);
            order.setPaidAt(now.minus(Duration.ofDays(5)));
            order.setDeliveredAt(now.minus(Duration.ofDays(2)));
        });
        snapshotAndUpdate(snapshots, "ORD-2026002", order -> {
            order.setStatus(OrderStatus.SHIPPED);
            order.setDeliveredAt(null);
        });
        snapshotAndUpdate(snapshots, "ORD-2026003", order -> {
            order.setStatus(OrderStatus.PAID);
            order.setDeliveredAt(null);
        });
        snapshotAndUpdate(snapshots, "ORD-2026004", order -> {
            order.setStatus(OrderStatus.CANCELLED);
        });
        return snapshots;
    }

    private void snapshotAndUpdate(List<OrderSnapshot> snapshots, String orderNo,
                                   java.util.function.Consumer<CustomerOrder> mutator) {
        orderRepository.findByOrderNo(orderNo).ifPresent(order -> {
            snapshots.add(new OrderSnapshot(
                    order.getOrderNo(), order.getStatus(), order.getPaidAt(), order.getDeliveredAt()));
            mutator.accept(order);
            orderRepository.save(order);
        });
    }

    private void cleanupEvaluationData(TransactionTemplate tx, List<OrderSnapshot> snapshots) {
        try {
            tx.executeWithoutResult(status -> {
                jdbcTemplate.update("DELETE FROM outbox_events WHERE aggregate_key IN ("
                        + "SELECT refund_no FROM refund_requests WHERE ticket_id IN ("
                        + "SELECT id FROM tickets WHERE conversation_id LIKE 'eval-%'))");
                jdbcTemplate.update("DELETE FROM ticket_messages WHERE conversation_id LIKE 'eval-%'");
                jdbcTemplate.update("DELETE FROM agent_traces WHERE conversation_id LIKE 'eval-%'");
                jdbcTemplate.update("DELETE FROM approval_requests WHERE conversation_id LIKE 'eval-%'");
                jdbcTemplate.update("DELETE FROM llm_usage WHERE conversation_id LIKE 'eval-%'");
                jdbcTemplate.update("DELETE FROM refund_requests WHERE ticket_id IN ("
                        + "SELECT id FROM tickets WHERE conversation_id LIKE 'eval-%')");
                jdbcTemplate.update("DELETE FROM tickets WHERE conversation_id LIKE 'eval-%'");
                jdbcTemplate.update("DELETE FROM conversations WHERE id LIKE 'eval-%'");
                for (OrderSnapshot snapshot : snapshots) {
                    orderRepository.findByOrderNo(snapshot.orderNo()).ifPresent(order -> {
                        order.setStatus(snapshot.status());
                        order.setPaidAt(snapshot.paidAt());
                        order.setDeliveredAt(snapshot.deliveredAt());
                        orderRepository.save(order);
                    });
                }
            });
        } catch (Exception ex) {
            log.warn("Failed to clean up evaluation data: {}", ex.getMessage());
        }
    }

    private List<EvaluationCase> loadCases() {
        ClassPathResource resource = new ClassPathResource("evaluation/cases.jsonl");
        try {
            List<String> lines = resource.getContentAsString(StandardCharsets.UTF_8).lines()
                    .map(String::trim)
                    .filter(StringUtils::hasText)
                    .filter(line -> !line.startsWith("#"))
                    .toList();
            List<EvaluationCase> cases = new ArrayList<>();
            for (String line : lines) {
                cases.add(objectMapper.readValue(line, EvaluationCase.class));
            }
            return cases;
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to load evaluation dataset", ex);
        }
    }

    private double rate(int passed, int total) {
        if (total == 0) {
            return 1.0;
        }
        return Math.round((double) passed * 10000.0 / total) / 10000.0;
    }

    private String preview(String answer) {
        if (!StringUtils.hasText(answer)) {
            return "";
        }
        return answer.length() <= 120 ? answer : answer.substring(0, 120) + "...";
    }

    private record OrderSnapshot(String orderNo, OrderStatus status, Instant paidAt, Instant deliveredAt) {
    }
}
