package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.support.agent.agent.AgentOrchestrator;
import com.support.agent.common.exception.BusinessException;
import com.support.agent.common.exception.ErrorCode;
import com.support.agent.evaluation.EvaluationService;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.dto.evaluation.EvaluationReport;
import com.support.agent.model.entity.CustomerOrder;
import com.support.agent.model.entity.RefundRequest;
import com.support.agent.model.entity.Ticket;
import com.support.agent.model.enums.OrderStatus;
import com.support.agent.model.enums.TicketStatus;
import com.support.agent.repository.CustomerOrderRepository;
import com.support.agent.repository.RefundRequestRepository;
import com.support.agent.service.TicketService;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "app.refund.outbox.enabled=false")
@ActiveProfiles("local")
class EvaluationIsolationTest {

    private static final String PRESET_CONVERSATION = "eval-business-001";
    private static final List<String> BUSINESS_TABLES = List.of(
            "conversations", "tickets", "ticket_messages", "agent_traces",
            "approval_requests", "refund_requests", "outbox_events");

    @Autowired
    private EvaluationService evaluationService;
    @Autowired
    private AgentOrchestrator orchestrator;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private CustomerOrderRepository orderRepository;
    @Autowired
    private RefundRequestRepository refundRepository;
    @Autowired
    private TicketService ticketService;

    private String isolatedBusinessOrderNo;

    @AfterEach
    void cleanupPresetConversation() {
        jdbcTemplate.update("DELETE FROM outbox_events WHERE aggregate_key IN ("
                + "SELECT refund_no FROM refund_requests WHERE ticket_id IN ("
                + "SELECT id FROM tickets WHERE conversation_id = ?))", PRESET_CONVERSATION);
        jdbcTemplate.update("DELETE FROM ticket_messages WHERE conversation_id = ?", PRESET_CONVERSATION);
        jdbcTemplate.update("DELETE FROM agent_traces WHERE conversation_id = ?", PRESET_CONVERSATION);
        jdbcTemplate.update("DELETE FROM llm_usage WHERE conversation_id = ?", PRESET_CONVERSATION);
        jdbcTemplate.update("DELETE FROM refund_requests WHERE ticket_id IN ("
                + "SELECT id FROM tickets WHERE conversation_id = ?)", PRESET_CONVERSATION);
        jdbcTemplate.update("DELETE FROM approval_requests WHERE conversation_id = ?", PRESET_CONVERSATION);
        jdbcTemplate.update("DELETE FROM tickets WHERE conversation_id = ?", PRESET_CONVERSATION);
        jdbcTemplate.update("DELETE FROM conversations WHERE id = ?", PRESET_CONVERSATION);
        if (isolatedBusinessOrderNo != null) {
            jdbcTemplate.update("DELETE FROM orders WHERE order_no = ?", isolatedBusinessOrderNo);
        }
    }

    @Test
    void evaluationDoesNotTouchPresetEvalConversationOrBusinessOrders() {
        String businessOrderNo = createDeliveredOrder();
        isolatedBusinessOrderNo = businessOrderNo;
        ChatResponse businessChat = orchestrator.chat(new ChatRequest(
                "CUST-001", PRESET_CONVERSATION, "我要退款，订单 " + businessOrderNo));
        assertThat(businessChat.requiresApproval()).isTrue();
        assertThat(businessChat.approvalNo()).isNotBlank();
        String presetTicketNo = businessChat.ticketNo();

        Map<String, Integer> rowsBefore = rowCounts();
        Map<String, OrderState> businessOrdersBefore = snapshots();
        List<Map<String, Object>> presetMessagesBefore = presetMessages();
        List<Map<String, Object>> presetTracesBefore = presetTraces();
        RefundRequest presetRefundBefore = refundRepository.findByRefundNo(businessChat.refundNo()).orElseThrow();

        EvaluationReport report = evaluationService.run();

        assertThat(report.total()).isGreaterThanOrEqualTo(150);
        assertThat(report.cases()).allSatisfy(result -> assertThat(result.passed()).isTrue());
        assertThat(rowCounts()).isEqualTo(rowsBefore);
        assertThat(snapshots()).isEqualTo(businessOrdersBefore);
        assertThat(presetMessages()).isEqualTo(presetMessagesBefore);
        assertThat(presetTraces()).isEqualTo(presetTracesBefore);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM conversations WHERE id = ?", Integer.class, PRESET_CONVERSATION))
                .isEqualTo(1);
        RefundRequest presetRefund = refundRepository.findByRefundNo(businessChat.refundNo()).orElseThrow();
        assertThat(presetRefund.getStatus()).isEqualTo(presetRefundBefore.getStatus());
        assertThat(presetRefund.getAmount()).isEqualByComparingTo(presetRefundBefore.getAmount());
        Ticket presetTicket = ticketService.getByTicketNo(presetTicketNo);
        assertThat(presetTicket.getStatus()).isEqualTo(businessChat.requiresApproval()
                ? TicketStatus.WAITING_APPROVAL : TicketStatus.IN_PROGRESS);
        assertThat(orderRepository.findAll())
                .noneMatch(order -> order.getOrderNo().startsWith("ORD-EV"));
    }

    @Test
    void concurrentEvaluationRunIsRejectedWhileAnotherRunIsInProgress() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<EvaluationReport> running = executor.submit(() -> evaluationService.run());
            waitUntilRunning();
            assertThatThrownBy(() -> evaluationService.run())
                    .isInstanceOf(BusinessException.class)
                    .extracting(ex -> ((BusinessException) ex).errorCode())
                    .isEqualTo(ErrorCode.INVALID_STATE);
            EvaluationReport report = running.get(60, TimeUnit.SECONDS);
            assertThat(report.passRate()).isGreaterThanOrEqualTo(0.90);
        } finally {
            executor.shutdownNow();
        }
    }

    private void waitUntilRunning() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (!evaluationService.isRunning() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertThat(evaluationService.isRunning()).isTrue();
    }

    private Map<String, Integer> rowCounts() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String table : BUSINESS_TABLES) {
            counts.put(table, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class));
        }
        return counts;
    }

    private Map<String, OrderState> snapshots() {
        Map<String, OrderState> states = new LinkedHashMap<>();
        for (String orderNo : List.of("ORD-2026001", "ORD-2026002", "ORD-2026003",
                "ORD-2026004", "ORD-2026005")) {
            CustomerOrder order = orderRepository.findByOrderNo(orderNo).orElseThrow();
            states.put(orderNo, new OrderState(order.getStatus(), order.getPaidAt(), order.getDeliveredAt()));
        }
        return states;
    }

    private List<Map<String, Object>> presetMessages() {
        return new ArrayList<>(jdbcTemplate.queryForList(
                "SELECT message_role, content, created_at FROM ticket_messages WHERE conversation_id = ? "
                        + "ORDER BY created_at, id", PRESET_CONVERSATION));
    }

    private List<Map<String, Object>> presetTraces() {
        return new ArrayList<>(jdbcTemplate.queryForList(
                "SELECT turn_no, step_no, agent, action, decision FROM agent_traces "
                        + "WHERE conversation_id = ? ORDER BY turn_no, step_no", PRESET_CONVERSATION));
    }

    private String createDeliveredOrder() {
        String orderNo = "ORD-ISO" + System.nanoTime();
        Instant now = Instant.now();
        CustomerOrder order = new CustomerOrder();
        order.setOrderNo(orderNo);
        order.setCustomerNo("CUST-001");
        order.setStatus(OrderStatus.DELIVERED);
        order.setTotalAmount(new BigDecimal("120.00"));
        order.setCurrency("CNY");
        order.setItemSummary("评估隔离测试商品 x1");
        order.setTrackingNo("SF-ISO");
        order.setCarrier("顺丰速运");
        order.setPaidAt(now.minus(Duration.ofDays(2)));
        order.setDeliveredAt(now.minus(Duration.ofDays(1)));
        orderRepository.save(order);
        return orderNo;
    }

    private record OrderState(OrderStatus status, Instant paidAt, Instant deliveredAt) {
    }
}
