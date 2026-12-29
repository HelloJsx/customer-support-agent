package com.support.agent.evaluation;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.support.agent.AuthTestSupport;
import com.support.agent.repository.EvaluationFeedbackCaseRepository;
import org.junit.jupiter.api.AfterEach;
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
class EvaluationFeedbackSecurityIntegrationTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private EvaluationFeedbackCaseRepository feedbackCaseRepository;

    @AfterEach
    void cleanup() {
        feedbackCaseRepository.deleteAll();
    }

    @Test
    void feedbackCaseEndpointsAreRestrictedToAdminAndServiceRoles() throws Exception {
        mockMvc.perform(get("/api/v1/evaluation/cases")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(40300));
        mockMvc.perform(get("/api/v1/evaluation/cases")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(40300));
        mockMvc.perform(get("/api/v1/evaluation/cases")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.adminToken(mockMvc))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data").isArray());
        mockMvc.perform(get("/api/v1/evaluation/cases")
                        .header("X-Service-Key", "demo-service-key"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/evaluation/cases/from-ticket/T-NONE")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(40300));
        mockMvc.perform(post("/api/v1/evaluation/cases/from-ticket/T-NONE")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.adminToken(mockMvc)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(40400));
    }
}
