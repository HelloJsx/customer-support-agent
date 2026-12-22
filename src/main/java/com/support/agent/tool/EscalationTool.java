package com.support.agent.tool;

import com.support.agent.model.dto.ticket.TicketResponse;
import com.support.agent.model.entity.Ticket;
import com.support.agent.service.TicketService;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Escalation tools. The ticket number is bound server-side so the model cannot escalate another
 * customer's ticket by supplying a different identifier.
 */
@Component
@RequiredArgsConstructor
public class EscalationTool {

    private final TicketService ticketService;

    public BoundEscalationTool bindTo(String ticketNo) {
        return new BoundEscalationTool(ticketService, ticketNo);
    }

    @RequiredArgsConstructor
    public static class BoundEscalationTool {

        private final TicketService ticketService;
        private final String ticketNo;
        private final AtomicBoolean escalated = new AtomicBoolean(false);

        @Tool(name = "escalateTicket", value = "将当前会话工单升级为人工客服处理，并标记为高优先级。")
        public TicketResponse escalateTicket(@P("升级原因或客户诉求摘要") String reason) {
            Ticket ticket = ticketService.getByTicketNo(ticketNo);
            ticketService.markEscalated(ticket);
            escalated.set(true);
            return TicketResponse.from(ticket);
        }

        public boolean isEscalated() {
            return escalated.get();
        }
    }
}
