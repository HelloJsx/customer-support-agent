package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = "app.refund.outbox.enabled=false")
@AutoConfigureMockMvc
@ActiveProfiles("local")
class AuthIntegrationTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void customerLoginSupportsMultipleCustomersAndResolvesIdentityFromToken() throws Exception {
        JsonNode customerOne = loginCustomer("CUST-001", "demo123456");
        JsonNode customerTwo = loginCustomer("CUST-002", "demo123456");
        assertThat(customerOne.path("tokenType").asText()).isEqualTo("Bearer");
        assertThat(customerOne.path("customerNo").asText()).isEqualTo("CUST-001");
        assertThat(customerOne.path("roles").toString()).contains("CUSTOMER");
        assertThat(customerTwo.path("customerNo").asText()).isEqualTo("CUST-002");

        String tokenOne = customerOne.path("accessToken").asText();
        String tokenTwo = customerTwo.path("accessToken").asText();
        assertThat(tokenOne).isNotBlank().isNotEqualTo(tokenTwo);

        // CUST-002 can read its own order without sending customerNo in the query.
        mockMvc.perform(get("/api/v1/orders/ORD-2026010")
                        .header("Authorization", "Bearer " + tokenTwo))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.orderNo").value("ORD-2026010"));

        // CUST-001 cannot read CUST-002's order even if it forges the query parameter.
        mockMvc.perform(get("/api/v1/orders/ORD-2026010")
                        .header("Authorization", "Bearer " + tokenOne))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(40400));
        mockMvc.perform(get("/api/v1/orders/ORD-2026010")
                        .param("customerNo", "CUST-002")
                        .header("Authorization", "Bearer " + tokenOne))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(40400));

        // Chat no longer needs customerNo in the body for customer tokens.
        mockMvc.perform(post("/api/v1/chat")
                        .header("Authorization", "Bearer " + tokenOne)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"message":"我的订单 ORD-2026001 到哪了？"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.answer").value(
                        org.hamcrest.Matchers.containsString("ORD-2026001")));
    }

    @Test
    void loginFailuresUseUniformUnauthenticatedError() throws Exception {
        assertLoginError("/api/v1/auth/customer/login",
                Map.of("customerNo", "CUST-001", "password", "wrong-password"));
        assertLoginError("/api/v1/auth/customer/login",
                Map.of("customerNo", "CUST-UNKNOWN", "password", "demo123456"));
        assertLoginError("/api/v1/auth/staff/login",
                Map.of("username", "staff-agent", "password", "wrong-password"));
        assertLoginError("/api/v1/auth/staff/login",
                Map.of("username", "staff-unknown", "password", "demo123456"));

        mockMvc.perform(post("/api/v1/auth/customer/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"customerNo\":\"\",\"password\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(40001));
    }

    @Test
    void staffLoginIssuesRoleScopedTokensAndIsolatesAdminWorkbench() throws Exception {
        String agent = AuthTestSupport.agentToken(mockMvc);
        String admin = AuthTestSupport.adminToken(mockMvc);
        String customer = AuthTestSupport.customerToken(mockMvc, "CUST-001");

        mockMvc.perform(get("/api/v1/auth/staff/me")
                        .header("Authorization", "Bearer " + agent))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.username").value("staff-agent"))
                .andExpect(jsonPath("$.data.roles[0]").value("AGENT"));
        mockMvc.perform(get("/api/v1/auth/staff/me")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.username").value("staff-admin"))
                .andExpect(jsonPath("$.data.roles[0]").value("ADMIN"));

        mockMvc.perform(get("/api/v1/tickets/stats")
                        .header("Authorization", "Bearer " + agent))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/evaluation/cases")
                        .header("Authorization", "Bearer " + agent))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/approvals/APPROVAL-NONE/decision")
                        .header("Authorization", "Bearer " + agent)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"approved\":true,\"decidedBy\":\"staff-agent\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/evaluation/cases")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/approvals/APPROVAL-NONE/decision")
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"approved\":true,\"decidedBy\":\"staff-admin\"}"))
                .andExpect(status().isNotFound());

        // Token kinds are isolated by role/audience.
        mockMvc.perform(get("/api/v1/auth/staff/me")
                        .header("Authorization", "Bearer " + customer))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/tickets/stats")
                        .header("Authorization", "Bearer " + customer))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/tickets/my")
                        .header("Authorization", "Bearer " + agent))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/tickets/my")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(status().isForbidden());
    }

    @Test
    void tamperedOrMissingTokensAreRejected() throws Exception {
        String token = AuthTestSupport.customerToken(mockMvc, "CUST-001");
        int payloadIndex = token.indexOf('.') + 2;
        char replacement = token.charAt(payloadIndex) == 'A' ? 'B' : 'A';
        String tampered = token.substring(0, payloadIndex) + replacement + token.substring(payloadIndex + 1);

        mockMvc.perform(get("/api/v1/tickets/my"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(40100));
        mockMvc.perform(get("/api/v1/tickets/my")
                        .header("Authorization", "Bearer " + tampered))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(40100));
        mockMvc.perform(get("/api/v1/tickets/my")
                        .header("Authorization", "Bearer not-a-jwt"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(40100));
    }

    @Test
    void staffIntegrationApiKeysStillWork() throws Exception {
        mockMvc.perform(get("/api/v1/usage/summary")
                        .header("X-API-Key", "demo-agent-key"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/evaluation/cases")
                        .header("X-API-Key", "demo-admin-key"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/tickets")
                        .header("X-Service-Key", "demo-service-key"))
                .andExpect(status().isOk());
    }

    private JsonNode loginCustomer(String customerNo, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/auth/customer/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("customerNo", customerNo, "password", password))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data");
    }

    private void assertLoginError(String path, Map<String, String> payload) throws Exception {
        mockMvc.perform(post(path)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(40100))
                .andExpect(jsonPath("$.message").value("账号或密码错误"));
    }
}
