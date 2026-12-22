package com.support.agent.tool;

import com.support.agent.model.dto.ticket.CreateTicketRequest;
import com.support.agent.model.dto.ticket.TicketResponse;
import com.support.agent.model.entity.Ticket;
import com.support.agent.model.enums.Intent;
import com.support.agent.service.TicketService;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Ticket tools. Customer and conversation identifiers are bound server-side per request.
 */
@Component
@RequiredArgsConstructor
public class TicketTool {

    private final TicketService ticketService;

    public BoundTicketTool bindTo(String customerNo, String conversationId) {
        return new BoundTicketTool(ticketService, customerNo, conversationId);
    }

    @RequiredArgsConstructor
    public static class BoundTicketTool {

        private final TicketService ticketService;
        private final String customerNo;
        private final String conversationId;

        @Tool(name = "createTicket", value = "创建人工工单，用于升级、投诉或无法自动处理的问题。")
        public TicketResponse createTicket(
                @P("工单标题") String subject,
                @P("问题描述") String description) {
            Ticket ticket = ticketService.createTicket(new CreateTicketRequest(
                    customerNo,
                    conversationId,
                    subject,
                    description,
                    Intent.ESCALATION,
                    null));
            return TicketResponse.from(ticket);
        }
    }
}
