package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.support.agent.model.entity.Ticket;
import com.support.agent.repository.TicketRepository;
import com.support.agent.service.TicketService;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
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
class AdminTakeoverIntegrationTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private TicketRepository ticketRepository;
    @Autowired
    private TicketService ticketService;

    @Test
    void humanTakeoverPausesAiAndHumanReplyIsVisibleToCustomer() throws Exception {
        String chatBody = mockMvc.perform(post("/api/v1/chat")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"customerNo":"CUST-001","message":"我的订单 ORD-2026001 到哪了？"}
                                """))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String conversationId = JsonPath.read(chatBody, "$.data.conversationId");
        String ticketNo = JsonPath.read(chatBody, "$.data.ticketNo");

        mockMvc.perform(post("/api/v1/tickets/" + ticketNo + "/messages")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"content":"还没接管就回复"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(40900));

        mockMvc.perform(post("/api/v1/tickets/" + ticketNo + "/takeover")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.humanHandled").value(true))
                .andExpect(jsonPath("$.data.assignee").value("staff-agent"))
                .andExpect(jsonPath("$.data.handledBy").value("staff-agent"));

        mockMvc.perform(post("/api/v1/tickets/" + ticketNo + "/messages")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"content":"您好，人工客服正在为您处理物流问题。"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.role").value("HUMAN_AGENT"))
                .andExpect(jsonPath("$.data.agentName").value("staff-agent"));

        mockMvc.perform(get("/api/v1/tickets/" + ticketNo)
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ticket.humanHandled").value(true))
                .andExpect(jsonPath("$.data.messages[?(@.role == 'HUMAN_AGENT')].content")
                        .value(org.hamcrest.Matchers.hasItem("您好，人工客服正在为您处理物流问题。")))
                .andExpect(jsonPath("$.data.traces[?(@.action == 'human_takeover')]").isNotEmpty())
                .andExpect(jsonPath("$.data.traces[?(@.action == 'human_reply')]").isNotEmpty());

        mockMvc.perform(post("/api/v1/chat")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"customerNo":"CUST-001","conversationId":"%s","message":"怎么还没发货？"}
                                """.formatted(conversationId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.handledByHuman").value(true))
                .andExpect(jsonPath("$.data.answer").value(org.hamcrest.Matchers.containsString("人工客服")))
                .andExpect(jsonPath("$.data.answer").value(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("订单 ORD-2026001"))));

        mockMvc.perform(post("/api/v1/tickets/" + ticketNo + "/release")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.humanHandled").value(false))
                .andExpect(jsonPath("$.data.assignee").doesNotExist());

        mockMvc.perform(post("/api/v1/chat")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"customerNo":"CUST-001","conversationId":"%s","message":"订单 ORD-2026001 到哪了？"}
                                """.formatted(conversationId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.handledByHuman").value(false))
                .andExpect(jsonPath("$.data.answer").value(org.hamcrest.Matchers.containsString("订单 ORD-2026001")));
    }

    @Test
    void takeoverRequiresAgentOrAdminRoleAndClosedTicketCannotBeTakenOver() throws Exception {
        String createBody = mockMvc.perform(post("/api/v1/tickets")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"customerNo":"CUST-001","subject":"人工工单","description":"测试关闭后不可接管","intent":"ESCALATION"}
                                """))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String ticketNo = JsonPath.read(createBody, "$.data.ticketNo");

        mockMvc.perform(post("/api/v1/tickets/" + ticketNo + "/takeover")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(40300));

        mockMvc.perform(post("/api/v1/tickets/" + ticketNo + "/takeover")
                        .header("X-Service-Key", "demo-service-key"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(40300));

        mockMvc.perform(patch("/api/v1/tickets/" + ticketNo + "/status")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status":"RESOLVED","resolution":"已处理"}
                                """))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/tickets/" + ticketNo + "/takeover")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(40900));
    }

    @Test
    void adminCanForceReleaseAnotherAgentsTakeover() throws Exception {
        String chatBody = mockMvc.perform(post("/api/v1/chat")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"customerNo":"CUST-001","message":"我的订单 ORD-2026001 到哪了？"}
                                """))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String ticketNo = JsonPath.read(chatBody, "$.data.ticketNo");

        mockMvc.perform(post("/api/v1/tickets/" + ticketNo + "/takeover")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.handledBy").value("staff-agent"));

        mockMvc.perform(post("/api/v1/tickets/" + ticketNo + "/release")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.adminToken(mockMvc))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.humanHandled").value(false));

        mockMvc.perform(post("/api/v1/tickets/" + ticketNo + "/takeover")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.handledBy").value("staff-agent"));

        mockMvc.perform(post("/api/v1/tickets/" + ticketNo + "/force-release")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.adminToken(mockMvc))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.humanHandled").value(false));

        mockMvc.perform(post("/api/v1/tickets/" + ticketNo + "/force-release")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc))))
                .andExpect(status().isForbidden());
    }

    @Test
    void expiredTakeoverAutoReleasesAndAiResumesOnNextCustomerMessage() throws Exception {
        String chatBody = mockMvc.perform(post("/api/v1/chat")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"customerNo":"CUST-001","message":"我的订单 ORD-2026002 到哪了？"}
                                """))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String conversationId = JsonPath.read(chatBody, "$.data.conversationId");
        String ticketNo = JsonPath.read(chatBody, "$.data.ticketNo");

        mockMvc.perform(post("/api/v1/tickets/" + ticketNo + "/takeover")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc))))
                .andExpect(status().isOk());
        expireTakeover(ticketNo);

        mockMvc.perform(post("/api/v1/chat")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"customerNo":"CUST-001","conversationId":"%s","message":"订单 ORD-2026002 到哪了？"}
                                """.formatted(conversationId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.handledByHuman").value(false))
                .andExpect(jsonPath("$.data.answer").value(
                        org.hamcrest.Matchers.containsString("订单 ORD-2026002")));

        Ticket ticket = ticketRepository.findByTicketNo(ticketNo).orElseThrow();
        assertThat(ticket.isHumanHandled()).isFalse();

        mockMvc.perform(get("/api/v1/chat/" + conversationId + "/messages")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].content").value(
                        org.hamcrest.Matchers.hasItem(org.hamcrest.Matchers.containsString("接管已超时"))));
    }

    @Test
    void releaseExpiredTakeoversReleasesIdleHumanTickets() throws Exception {
        String chatBody = mockMvc.perform(post("/api/v1/chat")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.customerToken(mockMvc, "CUST-001")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"customerNo":"CUST-001","message":"订单 ORD-2026003 到哪了？"}
                                """))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String ticketNo = JsonPath.read(chatBody, "$.data.ticketNo");

        mockMvc.perform(post("/api/v1/tickets/" + ticketNo + "/takeover")
                        .header("Authorization", AuthTestSupport.bearer(AuthTestSupport.agentToken(mockMvc))))
                .andExpect(status().isOk());
        expireTakeover(ticketNo);

        ticketService.releaseExpiredTakeovers();

        Ticket ticket = ticketRepository.findByTicketNo(ticketNo).orElseThrow();
        assertThat(ticket.isHumanHandled()).isFalse();
    }

    private void expireTakeover(String ticketNo) {
        Ticket ticket = ticketRepository.findByTicketNo(ticketNo).orElseThrow();
        ticket.setHumanLastActivityAt(Instant.now().minus(Duration.ofMinutes(31)));
        ticketRepository.saveAndFlush(ticket);
    }

    @Test
    void removedAdminFrontendIsNotServedAndApiStillRequiresAuth() throws Exception {
        mockMvc.perform(get("/admin/index.html"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/tickets"))
                .andExpect(status().isUnauthorized());
    }
}
