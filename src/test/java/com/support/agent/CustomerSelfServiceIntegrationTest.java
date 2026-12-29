package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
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
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = "app.refund.outbox.enabled=false")
@AutoConfigureMockMvc
@ActiveProfiles("local")
class CustomerSelfServiceIntegrationTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private CustomerOrderRepository orderRepository;

    @Test
    void customerCanQueryOwnTicketsAndApprovalsButNotOtherCustomers() throws Exception {
        String orderOne = createDeliveredOrder("CUST-001");
        JsonNode chatOne = chat("Authorization", AuthTestSupport.customerAuthorization(mockMvc, "CUST-001"),
                "CUST-001", "我要退款，订单 " + orderOne);
        String ticketNoOne = chatOne.get("ticketNo").asText();
        String approvalNoOne = chatOne.get("approvalNo").asText();
        assertThat(approvalNoOne).isNotBlank();

        String orderTwo = createDeliveredOrder("CUST-002");
        JsonNode chatTwo = chat("X-Service-Key", "demo-service-key", "CUST-002",
                "我要退款，订单 " + orderTwo);
        String ticketNoTwo = chatTwo.get("ticketNo").asText();
        String approvalNoTwo = chatTwo.get("approvalNo").asText();
        assertThat(approvalNoTwo).isNotBlank();

        mockMvc.perform(get("/api/v1/tickets/my")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001")))
                        .param("size", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[*].ticketNo", hasItem(ticketNoOne)))
                .andExpect(jsonPath("$.data.items[*].ticketNo", not(hasItem(ticketNoTwo))));

        mockMvc.perform(get("/api/v1/tickets")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001")))
                        .param("customerNo", "CUST-002")
                        .param("size", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[*].ticketNo", hasItem(ticketNoOne)))
                .andExpect(jsonPath("$.data.items[*].ticketNo", not(hasItem(ticketNoTwo))));

        mockMvc.perform(get("/api/v1/tickets/my/" + ticketNoOne)
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ticket.ticketNo").value(ticketNoOne))
                .andExpect(jsonPath("$.data.approvals[?(@.approvalNo == '" + approvalNoOne + "')]").isNotEmpty());

        mockMvc.perform(get("/api/v1/tickets/" + ticketNoOne)
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ticket.ticketNo").value(ticketNoOne));

        mockMvc.perform(get("/api/v1/tickets/my/" + ticketNoTwo)
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(40300));

        mockMvc.perform(get("/api/v1/tickets/" + ticketNoTwo)
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(40300));

        mockMvc.perform(get("/api/v1/approvals/my")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001")))
                        .param("size", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[*].approvalNo", hasItem(approvalNoOne)))
                .andExpect(jsonPath("$.data.items[*].approvalNo", not(hasItem(approvalNoTwo))));

        mockMvc.perform(get("/api/v1/approvals")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001")))
                        .param("size", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[*].approvalNo", hasItem(approvalNoOne)))
                .andExpect(jsonPath("$.data.items[*].approvalNo", not(hasItem(approvalNoTwo))));

        mockMvc.perform(get("/api/v1/approvals/my/" + approvalNoOne)
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.approvalNo").value(approvalNoOne))
                .andExpect(jsonPath("$.data.status").value("PENDING"));

        mockMvc.perform(get("/api/v1/approvals/" + approvalNoOne)
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.approvalNo").value(approvalNoOne));

        mockMvc.perform(get("/api/v1/approvals/my/" + approvalNoTwo)
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(40300));

        mockMvc.perform(get("/api/v1/approvals/" + approvalNoTwo)
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(40300));

        mockMvc.perform(get("/api/v1/tickets/stats")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001"))))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/v1/tickets/my")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc))))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/v1/tickets/my"))
                .andExpect(status().isUnauthorized());
    }

    private JsonNode chat(String headerName, String apiKey, String customerNo, String message) throws Exception {
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("customerNo", customerNo);
        payload.put("message", message);
        String body = mockMvc.perform(post("/api/v1/chat")
                        .header(headerName, apiKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(body).get("data");
    }

    private String createDeliveredOrder(String customerNo) {
        String orderNo = "ORD-CS" + System.nanoTime();
        Instant now = Instant.now();
        CustomerOrder order = new CustomerOrder();
        order.setOrderNo(orderNo);
        order.setCustomerNo(customerNo);
        order.setStatus(OrderStatus.DELIVERED);
        order.setTotalAmount(new BigDecimal("188.00"));
        order.setCurrency("CNY");
        order.setItemSummary("客户自助查询测试商品 x1");
        order.setTrackingNo("SF-CS");
        order.setCarrier("顺丰速运");
        order.setPaidAt(now.minus(Duration.ofDays(2)));
        order.setDeliveredAt(now.minus(Duration.ofDays(1)));
        orderRepository.save(order);
        return orderNo;
    }
}
