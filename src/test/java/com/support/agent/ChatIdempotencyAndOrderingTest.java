package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.support.agent.agent.AgentContext;
import com.support.agent.agent.AgentOrchestrator;
import com.support.agent.agent.ChatStreamListener;
import com.support.agent.agent.OrderAgent;
import com.support.agent.common.exception.BusinessException;
import com.support.agent.common.exception.ErrorCode;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.dto.chat.MessageView;
import com.support.agent.model.dto.chat.StreamMeta;
import com.support.agent.model.entity.CustomerOrder;
import com.support.agent.model.enums.MessageRole;
import com.support.agent.model.enums.OrderStatus;
import com.support.agent.repository.CustomerOrderRepository;
import com.support.agent.service.ConversationContextStore;
import com.support.agent.service.ConversationMemoryService;
import com.support.agent.service.TicketService;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "app.refund.outbox.enabled=false")
@ActiveProfiles("local")
class ChatIdempotencyAndOrderingTest {

    @Autowired
    private AgentOrchestrator orchestrator;
    @Autowired
    private TicketService ticketService;
    @Autowired
    private ConversationMemoryService conversationMemoryService;
    @Autowired
    private ConversationContextStore conversationContextStore;
    @Autowired
    private CustomerOrderRepository orderRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoSpyBean
    private OrderAgent orderAgent;

    private volatile String slowOrderNo;
    private volatile CountDownLatch slowOrderStarted;
    private volatile CountDownLatch releaseSlowOrder;

    @Test
    void concurrentDuplicateClientMessageIdCreatesOneTurnAndReplaysSameResponse() throws Exception {
        String orderNo = createDeliveredOrder();
        String message = "订单 " + orderNo + " 到哪了？";
        String clientMessageId = "msg-" + UUID.randomUUID();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        List<ChatResponse> responses = new CopyOnWriteArrayList<>();
        try {
            List<Future<?>> futures = List.of(
                    executor.submit(() -> {
                        start.await();
                        responses.add(orchestrator.chat(new ChatRequest(
                                "CUST-001", null, message, clientMessageId)));
                        return null;
                    }),
                    executor.submit(() -> {
                        start.await();
                        responses.add(orchestrator.chat(new ChatRequest(
                                "CUST-001", null, message, clientMessageId)));
                        return null;
                    }));
            start.countDown();
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(responses).hasSize(2);
        ChatResponse first = responses.get(0);
        ChatResponse second = responses.get(1);
        assertThat(first.conversationId()).isEqualTo(second.conversationId());
        assertThat(first.ticketNo()).isEqualTo(second.ticketNo());
        assertThat(first.answer()).isEqualTo(second.answer());
        assertThat(first.intent()).isEqualTo(second.intent());

        String conversationId = first.conversationId();
        assertThat(messageCount(conversationId)).isEqualTo(2);
        assertThat(traceCount(conversationId)).isEqualTo(first.trace().size());
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(DISTINCT turn_no) FROM agent_traces WHERE conversation_id = ?",
                Integer.class, conversationId)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM chat_idempotency WHERE customer_no = ? AND client_message_id = ?",
                Integer.class, "CUST-001", clientMessageId)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM chat_idempotency WHERE customer_no = ? AND client_message_id = ?",
                String.class, "CUST-001", clientMessageId)).isEqualTo("COMPLETED");
        assertThat(conversationMemoryService.history(conversationId)).hasSize(2);

        ChatResponse replay = orchestrator.chat(new ChatRequest(
                "CUST-001", null, message, clientMessageId));
        assertThat(replay.answer()).isEqualTo(first.answer());
        assertThat(replay.conversationId()).isEqualTo(conversationId);
        assertThat(messageCount(conversationId)).isEqualTo(2);
        assertThat(conversationMemoryService.history(conversationId)).hasSize(2);

        assertThatThrownBy(() -> orchestrator.chat(new ChatRequest(
                "CUST-001", null, message + " 另外一问", clientMessageId)))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).errorCode())
                .isEqualTo(ErrorCode.BAD_REQUEST);
        assertThatThrownBy(() -> orchestrator.chat(new ChatRequest(
                "CUST-001", "different-" + UUID.randomUUID(), message, clientMessageId)))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).errorCode())
                .isEqualTo(ErrorCode.BAD_REQUEST);
    }

    @Test
    void streamingRetryWithSameClientMessageIdReplaysWithoutDuplicatingTurn() {
        String orderNo = createDeliveredOrder();
        String message = "订单 " + orderNo + " 到哪了？";
        String clientMessageId = "stream-" + UUID.randomUUID();
        RecordingListener first = new RecordingListener();

        ChatResponse response = orchestrator.chatStreaming(
                new ChatRequest("CUST-001", null, message, clientMessageId), first);

        assertThat(first.done).isEqualTo(response);
        assertThat(messageCount(response.conversationId())).isEqualTo(2);

        RecordingListener retry = new RecordingListener();
        ChatResponse replayed = orchestrator.chatStreaming(
                new ChatRequest("CUST-001", null, message, clientMessageId), retry);

        assertThat(replayed.answer()).isEqualTo(response.answer());
        assertThat(replayed.conversationId()).isEqualTo(response.conversationId());
        assertThat(retry.meta).isNotNull();
        assertThat(retry.meta.conversationId()).isEqualTo(response.conversationId());
        assertThat(String.join("", retry.tokens)).isEqualTo(response.answer());
        assertThat(retry.done).isEqualTo(response);
        assertThat(messageCount(response.conversationId())).isEqualTo(2);
        assertThat(traceCount(response.conversationId())).isEqualTo(response.trace().size());
    }

    @Test
    void slowEarlierTurnDoesNotOverwriteLaterTurnOrderSlot() throws Exception {
        String orderA = createDeliveredOrder();
        String orderB = createDeliveredOrder();
        String conversationId = "conv-order-" + UUID.randomUUID();
        slowOrderNo = orderA;
        slowOrderStarted = new CountDownLatch(1);
        releaseSlowOrder = new CountDownLatch(1);
        doAnswer(invocation -> {
            AgentContext context = invocation.getArgument(0);
            if (slowOrderNo != null && context.getUserMessage().contains(slowOrderNo)) {
                slowOrderStarted.countDown();
                releaseSlowOrder.await(10, TimeUnit.SECONDS);
            }
            return invocation.callRealMethod();
        }).when(orderAgent).handle(any(AgentContext.class));

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<ChatResponse> turnA = executor.submit(() -> orchestrator.chat(new ChatRequest(
                    "CUST-001", conversationId, "订单 " + orderA + " 到哪了？", "a-" + UUID.randomUUID())));
            assertThat(slowOrderStarted.await(5, TimeUnit.SECONDS)).isTrue();
            Future<ChatResponse> turnB = executor.submit(() -> orchestrator.chat(new ChatRequest(
                    "CUST-001", conversationId, "订单 " + orderB + " 到哪了？", "b-" + UUID.randomUUID())));
            Thread.sleep(150);
            assertThat(turnB.isDone()).isFalse();
            releaseSlowOrder.countDown();

            ChatResponse responseA = turnA.get(20, TimeUnit.SECONDS);
            ChatResponse responseB = turnB.get(20, TimeUnit.SECONDS);
            assertThat(responseA.answer()).contains(orderA);
            assertThat(responseB.answer()).contains(orderB);
        } finally {
            slowOrderNo = null;
            executor.shutdownNow();
        }

        assertThat(conversationContextStore.get(conversationId).lastOrderNo()).isEqualTo(orderB);
        List<MessageView> messages = ticketService.messages(conversationId);
        assertThat(messages).hasSize(4);
        assertThat(messages.get(0).role()).isEqualTo(MessageRole.USER);
        assertThat(messages.get(0).content()).contains(orderA);
        assertThat(messages.get(1).role()).isEqualTo(MessageRole.ASSISTANT);
        assertThat(messages.get(2).role()).isEqualTo(MessageRole.USER);
        assertThat(messages.get(2).content()).contains(orderB);
        assertThat(messages.get(3).role()).isEqualTo(MessageRole.ASSISTANT);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(DISTINCT turn_no) FROM agent_traces WHERE conversation_id = ?",
                Integer.class, conversationId)).isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT turn_seq FROM conversations WHERE id = ?", Long.class, conversationId))
                .isEqualTo(2L);
        List<dev.langchain4j.data.message.ChatMessage> memory =
                conversationMemoryService.history(conversationId);
        assertThat(memory).hasSize(4);
        assertThat(memory.get(memory.size() - 1).toString()).contains(orderB);
    }

    private int messageCount(String conversationId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ticket_messages WHERE conversation_id = ?",
                Integer.class, conversationId);
        return count == null ? 0 : count;
    }

    private int traceCount(String conversationId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM agent_traces WHERE conversation_id = ?",
                Integer.class, conversationId);
        return count == null ? 0 : count;
    }

    private String createDeliveredOrder() {
        String orderNo = "ORD-ID" + System.nanoTime();
        Instant now = Instant.now();
        CustomerOrder order = new CustomerOrder();
        order.setOrderNo(orderNo);
        order.setCustomerNo("CUST-001");
        order.setStatus(OrderStatus.DELIVERED);
        order.setTotalAmount(new BigDecimal("99.00"));
        order.setCurrency("CNY");
        order.setItemSummary("幂等排序测试商品 x1");
        order.setTrackingNo("SF-ID");
        order.setCarrier("顺丰速运");
        order.setPaidAt(now.minus(Duration.ofDays(2)));
        order.setDeliveredAt(now.minus(Duration.ofDays(1)));
        orderRepository.save(order);
        return orderNo;
    }

    private static final class RecordingListener implements ChatStreamListener {

        private final List<String> tokens = new ArrayList<>();
        private StreamMeta meta;
        private ChatResponse done;

        @Override
        public void onMeta(StreamMeta meta) {
            this.meta = meta;
        }

        @Override
        public void onToken(String delta) {
            tokens.add(delta);
        }

        @Override
        public void onDone(ChatResponse response) {
            this.done = response;
        }
    }
}
