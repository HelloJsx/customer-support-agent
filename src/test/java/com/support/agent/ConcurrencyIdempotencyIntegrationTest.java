package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.support.agent.agent.AgentOrchestrator;
import com.support.agent.common.exception.BusinessException;
import com.support.agent.common.exception.ErrorCode;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.dto.refund.RefundDraftView;
import com.support.agent.model.entity.CustomerOrder;
import com.support.agent.model.entity.RefundRequest;
import com.support.agent.model.entity.Ticket;
import com.support.agent.model.enums.Intent;
import com.support.agent.model.enums.OrderStatus;
import com.support.agent.model.enums.RefundStatus;
import com.support.agent.model.enums.TicketPriority;
import com.support.agent.model.enums.TicketStatus;
import com.support.agent.repository.CustomerOrderRepository;
import com.support.agent.repository.RefundRequestRepository;
import com.support.agent.repository.TicketRepository;
import com.support.agent.service.ConversationMemoryService;
import com.support.agent.service.ConversationService;
import com.support.agent.service.RefundService;
import com.support.agent.service.TicketService;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "app.refund.outbox.enabled=false")
@ActiveProfiles("local")
class ConcurrencyIdempotencyIntegrationTest {

    @Autowired
    private AgentOrchestrator orchestrator;
    @Autowired
    private ConversationService conversationService;
    @Autowired
    private ConversationMemoryService conversationMemoryService;
    @Autowired
    private TicketService ticketService;
    @Autowired
    private RefundService refundService;
    @Autowired
    private TicketRepository ticketRepository;
    @Autowired
    private RefundRequestRepository refundRepository;
    @Autowired
    private CustomerOrderRepository orderRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void conversationIdValidationAndOwnershipDoNotLeakExistence() {
        assertThatThrownBy(() -> conversationService.getOrCreate("a".repeat(65), "CUST-001"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).errorCode())
                        .isEqualTo(ErrorCode.BAD_REQUEST));
        assertThatThrownBy(() -> conversationService.getOrCreate("bad id with space", "CUST-001"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).errorCode())
                        .isEqualTo(ErrorCode.BAD_REQUEST));

        String conversationId = "conv-owner-" + UUID.randomUUID();
        conversationService.getOrCreate(conversationId, "CUST-002");

        assertThatThrownBy(() -> conversationService.getOrCreate(conversationId, "CUST-001"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    BusinessException business = (BusinessException) ex;
                    assertThat(business.errorCode()).isEqualTo(ErrorCode.NOT_FOUND);
                    assertThat(business.getMessage()).contains("会话不存在");
                });
    }

    @Test
    void concurrentConversationCreationForSameNewIdReturnsSingleConversation() throws Exception {
        String conversationId = "conv-create-" + UUID.randomUUID();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        List<String> ids = new ArrayList<>();
        try {
            List<Future<String>> futures = List.of(
                    executor.submit(() -> {
                        start.await();
                        return conversationService.getOrCreate(conversationId, "CUST-001").getId();
                    }),
                    executor.submit(() -> {
                        start.await();
                        return conversationService.getOrCreate(conversationId, "CUST-001").getId();
                    }));
            start.countDown();
            for (Future<String> future : futures) {
                ids.add(future.get(15, TimeUnit.SECONDS));
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(ids).containsOnly(conversationId);
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM conversations WHERE id = ?", Integer.class, conversationId);
        assertThat(count).isEqualTo(1);
    }

    @Test
    void concurrentChatOnSameConversationCreatesSingleActiveTicketAndKeepsAllMessages()
            throws Exception {
        String conversationId = "conv-concurrent-" + UUID.randomUUID();
        conversationService.getOrCreate(conversationId, "CUST-001");

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        List<ChatResponse> responses = new ArrayList<>();
        try {
            List<Future<ChatResponse>> futures = List.of(
                    executor.submit(() -> {
                        start.await();
                        return orchestrator.chat(new ChatRequest(
                                "CUST-001", conversationId, "订单 ORD-2026001 到哪了？"));
                    }),
                    executor.submit(() -> {
                        start.await();
                        return orchestrator.chat(new ChatRequest(
                                "CUST-001", conversationId, "订单 ORD-2026001 到哪了？"));
                    }));
            start.countDown();
            for (Future<ChatResponse> future : futures) {
                responses.add(future.get(15, TimeUnit.SECONDS));
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(responses).hasSize(2);
        assertThat(responses.get(0).ticketNo()).isEqualTo(responses.get(1).ticketNo());
        Integer ticketCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM tickets WHERE conversation_id = ?", Integer.class, conversationId);
        assertThat(ticketCount).isEqualTo(1);
        assertThat(conversationMemoryService.history(conversationId)).hasSize(4);
        Integer messageCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ticket_messages WHERE conversation_id = ?",
                Integer.class, conversationId);
        assertThat(messageCount).isEqualTo(4);
    }

    @Test
    void concurrentTurnsOnSameTicketGetUniqueSequentialTraceNumbers() throws Exception {
        String conversationId = "conv-trace-" + UUID.randomUUID();
        conversationService.getOrCreate(conversationId, "CUST-001");
        int workers = 4;

        ExecutorService executor = Executors.newFixedThreadPool(workers);
        CountDownLatch start = new CountDownLatch(1);
        List<ChatResponse> responses = new ArrayList<>();
        try {
            List<Future<ChatResponse>> futures = new ArrayList<>();
            for (int i = 0; i < workers; i++) {
                futures.add(executor.submit(() -> {
                    start.await();
                    return orchestrator.chat(new ChatRequest(
                            "CUST-001", conversationId, "订单 ORD-2026001 到哪了？"));
                }));
            }
            start.countDown();
            for (Future<ChatResponse> future : futures) {
                responses.add(future.get(20, TimeUnit.SECONDS));
            }
        } finally {
            executor.shutdownNow();
        }

        String ticketNo = responses.get(0).ticketNo();
        assertThat(responses).extracting(ChatResponse::ticketNo).containsOnly(ticketNo);
        List<com.support.agent.model.dto.chat.AgentStepView> traces = ticketService.detail(ticketNo).traces();
        List<Integer> stepNos = traces.stream()
                .map(com.support.agent.model.dto.chat.AgentStepView::stepNo)
                .sorted()
                .toList();
        assertThat(stepNos).doesNotHaveDuplicates();
        assertThat(stepNos).containsExactlyElementsOf(
                java.util.stream.IntStream.rangeClosed(1, stepNos.size()).boxed().toList());
        assertThat(traces.stream()
                .map(com.support.agent.model.dto.chat.AgentStepView::turnNo)
                .distinct()
                .count()).isEqualTo(workers);
    }

    @Test
    void concurrentRefundDraftsAcrossTicketsForSameOrderShareSingleOpenDraft() throws Exception {
        String orderNo = createDeliveredOrder();
        String convA = "conv-refund-a-" + UUID.randomUUID();
        String convB = "conv-refund-b-" + UUID.randomUUID();
        conversationService.getOrCreate(convA, "CUST-001");
        conversationService.getOrCreate(convB, "CUST-001");
        Ticket ticketA = ticketService.findOrCreateActiveTicket(
                convA, "CUST-001", Intent.REFUND, "我要退款");
        Ticket ticketB = ticketService.findOrCreateActiveTicket(
                convB, "CUST-001", Intent.REFUND, "我也要退款");

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        List<RefundDraftView> drafts = new ArrayList<>();
        try {
            List<Future<RefundDraftView>> futures = List.of(
                    executor.submit(() -> {
                        start.await();
                        return refundService.createDraft(
                                orderNo, "CUST-001", "并发退款 A", ticketA.getId(), convA);
                    }),
                    executor.submit(() -> {
                        start.await();
                        return refundService.createDraft(
                                orderNo, "CUST-001", "并发退款 B", ticketB.getId(), convB);
                    }));
            start.countDown();
            for (Future<RefundDraftView> future : futures) {
                drafts.add(future.get(15, TimeUnit.SECONDS));
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(drafts).hasSize(2);
        assertThat(drafts.get(0).refundNo()).isEqualTo(drafts.get(1).refundNo());
        assertThat(drafts.get(0).approvalNo()).isEqualTo(drafts.get(1).approvalNo());
        assertThat(drafts).extracting(RefundDraftView::message)
                .anyMatch(message -> message.contains("退款草稿已生成"))
                .anyMatch(message -> message.contains("已有退款申请"));
        long refundRows = refundRepository.findAll().stream()
                .filter(row -> orderNo.equals(row.getOrderNo()))
                .count();
        assertThat(refundRows).isEqualTo(1);
        Integer approvalRows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM approval_requests WHERE summary LIKE ?",
                Integer.class, "%" + orderNo + "%");
        assertThat(approvalRows).isEqualTo(1);
    }

    @Test
    void openRefundKeyEnforcesOneOpenDraftButAllowsClosedHistory() {
        String orderNo = "ORD-OPEN-" + System.nanoTime();
        String convA = "conv-open-a-" + UUID.randomUUID();
        String convB = "conv-open-b-" + UUID.randomUUID();
        conversationService.getOrCreate(convA, "CUST-001");
        conversationService.getOrCreate(convB, "CUST-001");
        Ticket ticketA = ticketService.findOrCreateActiveTicket(
                convA, "CUST-001", Intent.REFUND, "退款 A");
        Ticket ticketB = ticketService.findOrCreateActiveTicket(
                convB, "CUST-001", Intent.REFUND, "退款 B");

        RefundRequest first = openRefund(orderNo, ticketA.getId());
        first = refundRepository.saveAndFlush(first);
        assertThat(first.getOpenOrderKey()).isEqualTo(orderNo);

        RefundRequest duplicate = openRefund(orderNo, ticketB.getId());
        RefundRequest finalDuplicate = duplicate;
        assertThatThrownBy(() -> refundRepository.saveAndFlush(finalDuplicate))
                .isInstanceOf(DataIntegrityViolationException.class);

        first.setStatus(RefundStatus.REJECTED);
        first = refundRepository.saveAndFlush(first);
        assertThat(first.getOpenOrderKey()).isNull();

        RefundRequest closed = refundRepository.saveAndFlush(openRefund(orderNo, ticketA.getId()));
        assertThat(closed.getId()).isNotNull();
        assertThat(closed.getOpenOrderKey()).isEqualTo(orderNo);
    }

    @Test
    void activeTicketScopeIsUniquePerConversationAndDomainAndClearsOnTerminalState() {
        String conversationId = "conv-active-" + UUID.randomUUID();
        conversationService.getOrCreate(conversationId, "CUST-001");
        Ticket active = ticketService.findOrCreateActiveTicket(
                conversationId, "CUST-001", Intent.ORDER, "订单查询");

        Ticket duplicate = new Ticket();
        duplicate.setTicketNo("T-DUP-" + System.nanoTime());
        duplicate.setConversationId(conversationId);
        duplicate.setCustomerNo("CUST-001");
        duplicate.setSubject("重复活跃工单");
        duplicate.setIntent(Intent.ORDER);
        duplicate.setStatus(TicketStatus.PENDING);
        duplicate.setPriority(TicketPriority.NORMAL);
        assertThatThrownBy(() -> ticketRepository.saveAndFlush(duplicate))
                .isInstanceOf(DataIntegrityViolationException.class);

        ticketService.transition(active, TicketStatus.RESOLVED);
        Ticket next = ticketService.findOrCreateActiveTicket(
                conversationId, "CUST-001", Intent.ORDER, "新订单查询");
        assertThat(next.getId()).isNotEqualTo(active.getId());
        assertThat(next.getStatus()).isEqualTo(TicketStatus.PENDING);
    }

    @Test
    void foreignKeysRejectOrphanChildRows() {
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO ticket_messages (id, ticket_id, conversation_id, message_role, "
                        + "content, citations, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                UUID.randomUUID(), UUID.randomUUID(), "conv-orphan", "USER", "orphan", "[]",
                java.sql.Timestamp.from(Instant.now()), java.sql.Timestamp.from(Instant.now())))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO refund_requests (id, refund_no, ticket_id, order_no, customer_no, "
                        + "amount, reason, status, version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                UUID.randomUUID(), "RF-ORPHAN-" + System.nanoTime(), UUID.randomUUID(),
                "ORD-ORPHAN", "CUST-001", new BigDecimal("1.00"), "orphan", "PENDING_APPROVAL",
                0L, java.sql.Timestamp.from(Instant.now()), java.sql.Timestamp.from(Instant.now())))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private RefundRequest openRefund(String orderNo, UUID ticketId) {
        RefundRequest request = new RefundRequest();
        request.setRefundNo("RF-" + LocalDate.now().toString().replace("-", "")
                + "-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase());
        request.setTicketId(ticketId);
        request.setOrderNo(orderNo);
        request.setCustomerNo("CUST-001");
        request.setAmount(new BigDecimal("88.00"));
        request.setReason("测试退款");
        request.setStatus(RefundStatus.PENDING_APPROVAL);
        return request;
    }

    private String createDeliveredOrder() {
        String orderNo = "ORD-CI" + System.nanoTime();
        Instant now = Instant.now();
        CustomerOrder order = new CustomerOrder();
        order.setOrderNo(orderNo);
        order.setCustomerNo("CUST-001");
        order.setStatus(OrderStatus.DELIVERED);
        order.setTotalAmount(new BigDecimal("88.00"));
        order.setCurrency("CNY");
        order.setItemSummary("并发幂等测试商品 x1");
        order.setPaidAt(now.minus(Duration.ofDays(2)));
        order.setDeliveredAt(now.minus(Duration.ofDays(1)));
        orderRepository.save(order);
        return orderNo;
    }
}
