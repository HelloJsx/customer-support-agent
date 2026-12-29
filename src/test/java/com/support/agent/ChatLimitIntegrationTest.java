package com.support.agent;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = {
        "app.refund.outbox.enabled=false",
        "app.chat.limits.max-requests-per-window=2",
        "app.chat.limits.window=1m",
        "app.chat.limits.max-concurrent-per-customer=1"
})
@AutoConfigureMockMvc
@ActiveProfiles("local")
class ChatLimitIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void rateLimitAndConcurrencyAreEnforcedPerCustomerForChatEndpoints() throws Exception {
        String tokenOne = AuthTestSupport.customerToken(mockMvc, "CUST-001");
        String tokenTwo = AuthTestSupport.customerToken(mockMvc, "CUST-002");

        // max-concurrent=1: two sequential requests succeeding also proves the permit is released.
        for (int i = 0; i < 2; i++) {
            mockMvc.perform(post("/api/v1/chat")
                            .header("Authorization", "Bearer " + tokenOne)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"message\":\"我的订单 ORD-2026001 到哪了？\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0));
        }
        mockMvc.perform(post("/api/v1/chat")
                        .header("Authorization", "Bearer " + tokenOne)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"我的订单 ORD-2026001 到哪了？\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value(42900));

        // Another customer has an independent quota.
        mockMvc.perform(post("/api/v1/chat")
                        .header("Authorization", "Bearer " + tokenTwo)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"你好\"}"))
                .andExpect(status().isOk());

        // Streaming shares the same admission; permit is held until the async pipeline exits.
        MvcResult streamResult = mockMvc.perform(post("/api/v1/chat/stream")
                        .header("Authorization", "Bearer " + tokenTwo)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"你好\"}"))
                .andExpect(request().asyncStarted())
                .andReturn();
        mockMvc.perform(asyncDispatch(streamResult))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/chat/stream")
                        .header("Authorization", "Bearer " + tokenTwo)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"你好\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value(42900));
    }
}
