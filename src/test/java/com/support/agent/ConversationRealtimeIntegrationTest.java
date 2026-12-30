package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.model.entity.CustomerOrder;
import com.support.agent.model.enums.OrderStatus;
import com.support.agent.repository.CustomerOrderRepository;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = {
        "app.agent.sse-timeout=500ms",
        "app.agent.conversation-events-heartbeat=1s",
        "app.refund.outbox.enabled=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("local")
class ConversationRealtimeIntegrationTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private CustomerOrderRepository orderRepository;

    @Test
    void humanReplyPushesSseEventAndSupportsIncrementalHistoryPull() throws Exception {
        JsonNode chat = chat("Authorization", AuthTestSupport.customerAuthorization(mockMvc, "CUST-001"),
                "CUST-001", null, "我的订单 ORD-2026001 到哪了？");
        String conversationId = chat.get("conversationId").asText();
        String ticketNo = chat.get("ticketNo").asText();

        mockMvc.perform(post("/api/v1/tickets/" + ticketNo + "/takeover")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc))))
                .andExpect(status().isOk());

        MvcResult sseResult = mockMvc.perform(get("/api/v1/chat/" + conversationId + "/events")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001"))))
                .andExpect(request().asyncStarted())
                .andReturn();

        String replyContent = "人工客服回复：您的包裹正在派送中，请留意快递员电话。";
        mockMvc.perform(post("/api/v1/tickets/" + ticketNo + "/messages")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("content", replyContent))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.role").value("HUMAN_AGENT"));

        String sseBody = awaitSseEvents(sseResult);
        Map<String, List<String>> events = parseSse(sseBody);
        assertThat(events.get("connected")).isNotEmpty();
        assertThat(events.get("message"))
                .anySatisfy(data -> assertThat(data).contains(replyContent).contains("HUMAN_AGENT"));

        JsonNode allMessages = history(conversationId).get("data");
        assertThat(allMessages.size()).isGreaterThanOrEqualTo(3);
        String firstMessageId = allMessages.get(0).get("id").asText();

        JsonNode afterFirst = readJson(mockMvc.perform(get("/api/v1/chat/" + conversationId + "/messages")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001")))
                        .param("afterId", firstMessageId)
                        .param("limit", "10"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).get("data");
        assertThat(afterFirst.size()).isGreaterThanOrEqualTo(1);
        assertThat(afterFirst.findValuesAsText("id")).doesNotContain(firstMessageId);
        assertThat(afterFirst.findValuesAsText("content")).contains(replyContent);

        JsonNode limited = readJson(mockMvc.perform(get("/api/v1/chat/" + conversationId + "/messages")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001")))
                        .param("afterId", firstMessageId)
                        .param("limit", "1"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).get("data");
        assertThat(limited.size()).isEqualTo(1);

        JsonNode future = readJson(mockMvc.perform(get("/api/v1/chat/" + conversationId + "/messages")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001")))
                        .param("since", Instant.now().plusSeconds(3600).toString()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).get("data");
        assertThat(future.size()).isZero();

        JsonNode past = readJson(mockMvc.perform(get("/api/v1/chat/" + conversationId + "/messages")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001")))
                        .param("since", Instant.now().minus(Duration.ofMinutes(5)).toString()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).get("data");
        assertThat(past.findValuesAsText("content")).contains(replyContent);
    }

    @Test
    void approvalDecisionPushesSystemMessageEventToCustomer() throws Exception {
        String orderNo = createDeliveredOrder("CUST-001");
        JsonNode chat = chat("Authorization", AuthTestSupport.customerAuthorization(mockMvc, "CUST-001"),
                "CUST-001", null, "我要退款，订单 " + orderNo);
        String conversationId = chat.get("conversationId").asText();
        String approvalNo = chat.get("approvalNo").asText();
        assertThat(approvalNo).isNotBlank();

        MvcResult sseResult = mockMvc.perform(get("/api/v1/chat/" + conversationId + "/events")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001"))))
                .andExpect(request().asyncStarted())
                .andReturn();

        mockMvc.perform(post("/api/v1/approvals/" + approvalNo + "/decision")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.adminToken(mockMvc)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"approved":true,"decidedBy":"test-admin","comment":"符合退款条件"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("APPROVED"));

        String sseBody = awaitSseEvents(sseResult);
        Map<String, List<String>> events = parseSse(sseBody);
        assertThat(events.get("message"))
                .anySatisfy(data -> assertThat(data).contains("人工审批通过").contains("SYSTEM"));

        JsonNode history = history(conversationId).get("data");
        assertThat(history.findValuesAsText("content"))
                .anyMatch(content -> content.contains("人工审批通过"));
    }

    @Test
    void eventsStreamSendsHeartbeatCommentsWhileIdle() throws Exception {
        JsonNode chat = chat("Authorization", AuthTestSupport.customerAuthorization(mockMvc, "CUST-001"),
                "CUST-001", null, "你好");
        String conversationId = chat.get("conversationId").asText();

        MvcResult sseResult = mockMvc.perform(get("/api/v1/chat/" + conversationId + "/events")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001"))))
                .andExpect(request().asyncStarted())
                .andReturn();

        long deadline = System.currentTimeMillis() + 5000;
        String body = "";
        while (System.currentTimeMillis() < deadline) {
            body = sseResult.getResponse().getContentAsString(StandardCharsets.UTF_8);
            if (body.contains(":heartbeat")) {
                break;
            }
            Thread.sleep(50);
        }
        try {
            sseResult.getRequest().getAsyncContext().complete();
        } catch (Exception ignored) {
            // Async context may already be complete.
        }

        assertThat(body).contains("event:connected").contains(":heartbeat");
        assertThat(sseResult.getResponse().getHeader("Cache-Control")).isEqualTo("no-cache");
        assertThat(sseResult.getResponse().getHeader("X-Accel-Buffering")).isEqualTo("no");
    }

    private MvcResult performChat(String headerName, String apiKey, String customerNo,
                                  String conversationId, String message) throws Exception {
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("customerNo", customerNo);
        payload.put("message", message);
        if (conversationId != null) {
            payload.put("conversationId", conversationId);
        }
        return mockMvc.perform(post("/api/v1/chat")
                        .header(headerName, apiKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isOk())
                .andReturn();
    }

    private JsonNode chat(String headerName, String apiKey, String customerNo,
                          String conversationId, String message) throws Exception {
        return readJson(performChat(headerName, apiKey, customerNo, conversationId, message)
                .getResponse().getContentAsString(StandardCharsets.UTF_8)).get("data");
    }

    private JsonNode history(String conversationId) throws Exception {
        return readJson(mockMvc.perform(get("/api/v1/chat/" + conversationId + "/messages")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001"))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode readJson(String body) throws Exception {
        return objectMapper.readTree(body);
    }

    private String awaitSseEvents(MvcResult result) throws Exception {
        long deadline = System.currentTimeMillis() + 3000;
        String body = "";
        while (System.currentTimeMillis() < deadline) {
            body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
            if (body.contains("event:message")) {
                break;
            }
            Thread.sleep(20);
        }
        try {
            result.getRequest().getAsyncContext().complete();
        } catch (Exception ignored) {
            // Async context may already be complete.
        }
        return body;
    }

    private Map<String, List<String>> parseSse(String body) {
        Map<String, List<String>> events = new LinkedHashMap<>();
        String currentEvent = null;
        for (String line : body.split("\\r?\\n")) {
            if (line.startsWith("event:")) {
                currentEvent = line.substring("event:".length()).trim();
            } else if (line.startsWith("data:") && currentEvent != null) {
                events.computeIfAbsent(currentEvent, key -> new ArrayList<>())
                        .add(line.substring("data:".length()).trim());
            }
        }
        return events;
    }

    private String createDeliveredOrder(String customerNo) {
        String orderNo = "ORD-RT" + System.nanoTime();
        Instant now = Instant.now();
        CustomerOrder order = new CustomerOrder();
        order.setOrderNo(orderNo);
        order.setCustomerNo(customerNo);
        order.setStatus(OrderStatus.DELIVERED);
        order.setTotalAmount(new BigDecimal("128.00"));
        order.setCurrency("CNY");
        order.setItemSummary("实时通知测试商品 x1");
        order.setTrackingNo("SF-RT");
        order.setCarrier("顺丰速运");
        order.setPaidAt(now.minus(Duration.ofDays(2)));
        order.setDeliveredAt(now.minus(Duration.ofDays(1)));
        orderRepository.save(order);
        return orderNo;
    }
}
