package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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
class StreamingChatIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void streamEndpointEmitsMetaTokenAndDoneEvents() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/chat/stream")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"customerNo":"CUST-001","message":"我的订单 ORD-2026001 到哪了？"}
                                """))
                .andExpect(request().asyncStarted())
                .andReturn();

        String body = mockMvc.perform(asyncDispatch(result))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        Map<String, List<String>> events = parseSse(body);
        assertThat(events.get("meta")).hasSize(1);
        assertThat(events.get("done")).hasSize(1);
        assertThat(events.get("token")).isNotEmpty();

        JsonNode meta = objectMapper.readTree(events.get("meta").get(0));
        assertThat(meta.get("ticketNo").asText()).isNotBlank();
        assertThat(meta.get("intent").asText()).isEqualTo("ORDER");

        StringBuilder streamed = new StringBuilder();
        for (String token : events.get("token")) {
            streamed.append(objectMapper.readTree(token).get("delta").asText());
        }
        JsonNode done = objectMapper.readTree(events.get("done").get(0));
        assertThat(done.get("answer").asText()).isEqualTo(streamed.toString());
        assertThat(done.get("answer").asText()).contains("订单 ORD-2026001");
        assertThat(done.get("handledByHuman").asBoolean()).isFalse();
    }

    @Test
    void streamEndpointEnforcesAuthenticationAndCustomerIsolation() throws Exception {
        mockMvc.perform(post("/api/v1/chat/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"customerNo":"CUST-001","message":"你好"}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(40100));

        MvcResult spoofed = mockMvc.perform(post("/api/v1/chat/stream")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"customerNo":"CUST-002","message":"你好"}
                                """))
                .andExpect(request().asyncStarted())
                .andReturn();
        String spoofedBody = mockMvc.perform(asyncDispatch(spoofed))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        Map<String, List<String>> spoofedEvents = parseSse(spoofedBody);
        assertThat(spoofedEvents.get("done")).hasSize(1);
        JsonNode done = objectMapper.readTree(spoofedEvents.get("done").get(0));
        String ticketNo = done.get("ticketNo").asText();
        mockMvc.perform(get("/api/v1/tickets/" + ticketNo)
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ticket.customerNo").value("CUST-001"));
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
}
