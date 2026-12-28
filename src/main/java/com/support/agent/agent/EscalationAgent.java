package com.support.agent.agent;

import com.support.agent.agent.loop.ToolInvocationCollector;
import com.support.agent.agent.loop.ToolLoopService;
import com.support.agent.agent.loop.ToolLoopService.ToolLoopResult;
import com.support.agent.config.AgentProperties;
import com.support.agent.config.PromptLoader;
import com.support.agent.model.entity.Ticket;
import com.support.agent.model.enums.AgentType;
import com.support.agent.service.TicketService;
import com.support.agent.tool.EscalationTool;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class EscalationAgent implements SupportAgent {

    private final TicketService ticketService;
    private final EscalationTool escalationTool;
    private final ToolLoopService toolLoopService;
    private final PromptLoader promptLoader;
    private final AgentProperties agentProperties;

    @Override
    public AgentResponse handle(AgentContext context) {
        if (agentProperties.isToolLoopEnabled() && toolLoopService.isAvailable()) {
            Optional<AgentResponse> agentic = toolLoopEscalate(context);
            if (agentic.isPresent()) {
                return agentic.get();
            }
        }
        return deterministicEscalate(context);
    }

    private Optional<AgentResponse> toolLoopEscalate(AgentContext context) {
        EscalationTool.BoundEscalationTool bound = escalationTool.bindTo(context.getTicketNo());
        Optional<ToolLoopResult> agentic = toolLoopService.run(
                promptLoader.get("escalation-agentic"), context, bound);
        if (agentic.isEmpty() || !bound.isEscalated()) {
            // Never accept an answer that merely claims escalation without actually escalating.
            return Optional.empty();
        }
        return Optional.of(AgentResponse.builder()
                .agent(AgentType.ESCALATION)
                .content(agentic.get().answer())
                .toolsUsed(agentic.get().toolsUsed())
                .build());
    }

    private AgentResponse deterministicEscalate(AgentContext context) {
        Ticket ticket = ticketService.getByTicketNo(context.getTicketNo());
        long started = System.currentTimeMillis();
        ticketService.markEscalated(ticket);
        long latencyMs = System.currentTimeMillis() - started;
        context.captureToolInvocations(List.of(ToolInvocationCollector.invocation(
                "escalateTicket", ticket.getTicketNo(),
                "status=" + ticket.getStatus() + ", assignee=" + ticket.getAssignee(),
                latencyMs, context.getIntent())));

        String content = "已为您转接人工客服，工单号：" + ticket.getTicketNo() + "。\n"
                + "人工客服会尽快跟进，您也可以继续在此补充问题细节。";
        return AgentResponse.builder()
                .agent(AgentType.ESCALATION)
                .content(content)
                .toolsUsed(List.of("escalateTicket(" + ticket.getTicketNo() + ")"))
                .build();
    }
}
