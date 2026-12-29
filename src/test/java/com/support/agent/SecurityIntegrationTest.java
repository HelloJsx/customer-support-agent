package com.support.agent;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
class SecurityIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void missingCredentialReturnsUniform401() throws Exception {
        mockMvc.perform(get("/api/v1/tickets"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(40100))
                .andExpect(jsonPath("$.traceId").isNotEmpty());
    }

    @Test
    void invalidCredentialReturns401() throws Exception {
        mockMvc.perform(get("/api/v1/customers/CUST-001/orders")
                        .header("X-API-Key", "wrong-key"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(40100));
    }

    @Test
    void publicHealthEndpointIsAccessible() throws Exception {
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk());
    }

    @Test
    void customerTokenCanChatButCannotAccessOtherCustomerData() throws Exception {
        mockMvc.perform(post("/api/v1/chat")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"customerNo":"CUST-001","message":"我的订单 ORD-2026001 到哪了？"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        mockMvc.perform(get("/api/v1/customers/CUST-001/orders")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        mockMvc.perform(get("/api/v1/customers/CUST-002/orders")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(40300));

        // Spoofed body customerNo is ignored: the server always resolves identity from the token.
        String spoofed = mockMvc.perform(post("/api/v1/chat")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"customerNo":"CUST-002","message":"查一下订单"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString();
        String spoofedTicketNo = com.jayway.jsonpath.JsonPath.read(spoofed, "$.data.ticketNo");
        mockMvc.perform(get("/api/v1/tickets/" + spoofedTicketNo)
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ticket.customerNo").value("CUST-001"));

        mockMvc.perform(get("/api/v1/tickets")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.items").isArray());

        mockMvc.perform(get("/api/v1/tickets/stats")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(40300));

        mockMvc.perform(get("/api/v1/customers/CUST-001/orders")
                        .header("X-API-Key", "demo-customer-key"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(40100));
        mockMvc.perform(post("/api/v1/chat")
                        .header("Authorization", "Bearer demo-customer-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"customerNo":"CUST-001","message":"查一下订单"}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(40100));
    }

    @Test
    void serviceKeyCanCallInternalEndpointsButNotAdminDecision() throws Exception {
        mockMvc.perform(post("/api/v1/evaluation/run")
                        .header("X-Service-Key", "demo-service-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        mockMvc.perform(get("/api/v1/tickets")
                        .header("X-Service-Key", "demo-service-key"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/approvals/APPROVAL-NONE/decision")
                        .header("X-Service-Key", "demo-service-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"approved":true,"decidedBy":"service"}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(40300));
    }

    @Test
    void usageEndpointRequiresStaffRole() throws Exception {
        mockMvc.perform(get("/api/v1/usage/summary"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(40100));

        mockMvc.perform(get("/api/v1/usage/summary")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(40300));

        mockMvc.perform(get("/api/v1/usage/summary")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.byAgent").isArray());
    }

    @Test
    void adminKeyCanReachApprovalDecisionWhileAgentCannot() throws Exception {
        String body = """
                {"approved":true,"decidedBy":"admin"}
                """;

        mockMvc.perform(post("/api/v1/approvals/APPROVAL-NONE/decision")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.adminToken(mockMvc)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(40400));

        mockMvc.perform(post("/api/v1/approvals/APPROVAL-NONE/decision")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(40300));
    }
}
