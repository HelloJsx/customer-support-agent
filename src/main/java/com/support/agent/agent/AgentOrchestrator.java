package com.support.agent.agent;

import com.support.agent.agent.ParallelAgentDispatcher.AgentRun;
import com.support.agent.agent.ParallelAgentDispatcher.DispatchOutcome;
import com.support.agent.config.AgentProperties;
import com.support.agent.model.dto.chat.AgentStepView;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.dto.chat.StreamMeta;
import com.support.agent.model.entity.Conversation;
import com.support.agent.model.entity.Ticket;
import com.support.agent.model.enums.AgentType;
import com.support.agent.model.enums.Intent;
import com.support.agent.model.enums.MessageRole;
import com.support.agent.model.enums.TicketStatus;
import com.support.agent.service.AgentTraceService;
import com.support.agent.service.ConversationMemoryService;
import com.support.agent.service.ConversationService;
import com.support.agent.service.LlmUsageService;
import com.support.agent.service.TicketService;
import dev.langchain4j.data.message.ChatMessage;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

/**
 * Supervisor pipeline:
 *
 * <pre>
 * route intent -> create/attach ticket -> specialist agent -> reviewer -> persist -> respond
 * </pre>
 *
 * Every step is persisted in {@code agent_traces} for auditability.
 */
@Service
@RequiredArgsConstructor
public class AgentOrchestrator {

    private static final int STREAM_CHUNK_SIZE = 12;

    private final IntentClassifier intentClassifier;
    private final ConversationService conversationService;
    private final ConversationMemoryService conversationMemoryService;
    private final TicketService ticketService;
    private final AgentTraceService agentTraceService;
    private final KnowledgeAgent knowledgeAgent;
    private final OrderAgent orderAgent;
    private final RefundAgent refundAgent;
    private final EscalationAgent escalationAgent;
    private final ReviewerAgent reviewerAgent;
    private final ParallelAgentDispatcher parallelAgentDispatcher;
    private final AgentProperties agentProperties;
    private final LlmUsageService llmUsageService;
    private final PlatformTransactionManager transactionManager;

    @Transactional
    public ChatResponse chat(ChatRequest request) {
        llmUsageService.begin();
        try {
            return doChat(request);
        } finally {
            llmUsageService.clear();
        }
    }

    private ChatResponse doChat(ChatRequest request) {
        Prepared prepared = prepare(request, null, null, null);
        if (prepared.humanResponse() != null) {
            return prepared.humanResponse();
        }
        long agentStarted = System.currentTimeMillis();
        DispatchOutcome outcome = dispatch(prepared.routing(), prepared.context());
        long agentLatency = System.currentTimeMillis() - agentStarted;
        return persistResponse(prepared, outcome, agentLatency);
    }

    /**
     * Streaming variant: preparation and persistence run in short transactions while the agent
     * dispatch (including LLM token streaming) runs outside any database transaction.
     *
     * <p>Only low-risk read-only non-tool-loop answers may stream model tokens directly. Sensitive
     * (REFUND / ESCALATION), tool-loop and parallel paths suppress token streaming until the
     * reviewer has approved the final answer, then emit the final text in fixed chunks. If a
     * directly streamed answer is rewritten by the reviewer, an explicit {@code replace} event is
     * emitted so the client can align with {@code done.answer} and persisted content.</p>
     */
    public ChatResponse chatStreaming(ChatRequest request, ChatStreamListener listener) {
        llmUsageService.begin();
        try {
            TransactionTemplate tx = new TransactionTemplate(transactionManager);
            StringBuilder streamedContent = new StringBuilder();
            Long streamDeadlineNanos = System.nanoTime() + agentProperties.getStreamTimeout().toNanos();
            Prepared prepared = tx.execute(status ->
                    prepare(request, listener, streamedContent, streamDeadlineNanos));
            if (prepared == null) {
                throw new IllegalStateException("Failed to prepare chat request");
            }
            if (prepared.humanResponse() != null) {
                ChatResponse human = prepared.humanResponse();
                listener.onMeta(new StreamMeta(human.conversationId(), human.ticketNo(),
                        human.intent(), human.confidence(), human.routingReason()));
                emitChunks(human.answer(), listener);
                listener.onDone(human);
                return human;
            }
            boolean directStreaming = prepared.context().getTokenSink() != null;
            listener.onMeta(new StreamMeta(prepared.conversationId(), prepared.ticket().getTicketNo(),
                    prepared.routing().intent(), prepared.routing().confidence(), prepared.routing().reason()));
            if (!directStreaming) {
                listener.onProgress(progressFor(prepared.routing().intent()));
            }
            long agentStarted = System.currentTimeMillis();
            DispatchOutcome outcome = dispatch(prepared.routing(), prepared.context());
            long agentLatency = System.currentTimeMillis() - agentStarted;
            if (!directStreaming && agentProperties.isReviewerEnabled()) {
                listener.onProgress("正在安全审查回复内容");
            }
            ChatResponse response = tx.execute(status -> persistResponse(prepared, outcome, agentLatency));
            if (response == null) {
                throw new IllegalStateException("Failed to persist chat response");
            }
            String finalAnswer = response.answer();
            if (directStreaming) {
                String streamed = streamedContent.toString();
                if (!StringUtils.hasText(streamed)) {
                    emitChunks(finalAnswer, listener);
                } else if (!streamed.equals(finalAnswer)) {
                    listener.onReplace(finalAnswer);
                }
            } else {
                emitChunks(finalAnswer, listener);
            }
            listener.onDone(response);
            return response;
        } finally {
            llmUsageService.clear();
        }
    }

    private Prepared prepare(ChatRequest request, ChatStreamListener listener,
                             StringBuilder streamedContent, Long streamDeadlineNanos) {
        Conversation conversation = conversationService.getOrCreate(request.conversationId(), request.customerNo());
        String conversationId = conversation.getId();
        conversationMemoryService.addUserMessage(conversationId, request.message());
        List<ChatMessage> history = conversationMemoryService.history(conversationId);

        Optional<Ticket> humanTicket = ticketService.findHumanHandledActiveTicket(conversationId);
        if (humanTicket.isPresent()) {
            ChatResponse human = handleHumanHandled(humanTicket.get(), conversationId, request);
            return new Prepared(conversationId, request, null, null, null, human, new ArrayList<>());
        }

        long routeStarted = System.currentTimeMillis();
        RoutingDecision routing = intentClassifier.classify(request.message());
        long routeLatency = System.currentTimeMillis() - routeStarted;

        Ticket ticket = ticketService.findOrCreateActiveTicket(
                conversationId, request.customerNo(), routing.intent(), request.message());
        ticketService.appendMessage(
                ticket.getId(), conversationId, MessageRole.USER, request.message(), List.of(), null);

        List<AgentStepView> steps = new ArrayList<>();
        steps.add(agentTraceService.record(
                ticket.getId(), conversationId, 1, AgentType.SUPERVISOR, "classify_intent",
                request.message(), routing.intent().name(), routing.intent().name(), routeLatency));

        Consumer<String> tokenSink = null;
        if (listener != null && isSafeToStreamDirectly(routing.intent(), routing.parallelIntents())) {
            tokenSink = token -> {
                if (StringUtils.hasText(token)) {
                    streamedContent.append(token);
                    listener.onToken(token);
                }
            };
        }
        AgentContext context = AgentContext.builder()
                .conversationId(conversationId)
                .customerNo(request.customerNo())
                .userMessage(request.message())
                .intent(routing.intent())
                .confidence(routing.confidence())
                .routingReason(routing.reason())
                .ticketId(ticket.getId())
                .ticketNo(ticket.getTicketNo())
                .history(history)
                .tokenSink(tokenSink)
                .streamDeadlineNanos(streamDeadlineNanos)
                .build();
        return new Prepared(conversationId, request, routing, ticket, context, null, steps);
    }

    /**
     * Direct model token streaming is only allowed for low-risk read-only single-agent answers
     * without tool loops or parallel fan-out. Everything else is reviewed first and emitted as
     * final chunks so client text, done.answer and persisted content stay identical.
     */
    boolean isSafeToStreamDirectly(Intent intent, List<Intent> parallelIntents) {
        if (intent != Intent.KNOWLEDGE && intent != Intent.ORDER) {
            return false;
        }
        if (agentProperties.isToolLoopEnabled()) {
            return false;
        }
        return !agentProperties.isParallelAgentsEnabled()
                || parallelIntents == null
                || parallelIntents.isEmpty();
    }

    private String progressFor(Intent intent) {
        return switch (intent) {
            case REFUND -> "正在校验退款资格并创建退款草稿";
            case ORDER -> "正在查询订单与物流信息";
            case KNOWLEDGE -> "正在检索知识库资料";
            case ESCALATION, UNKNOWN -> "正在为您转接人工客服";
        };
    }

    private ChatResponse persistResponse(Prepared prepared, DispatchOutcome outcome, long agentLatency) {
        Ticket ticket = prepared.ticket();
        String conversationId = prepared.conversationId();
        String userMessage = prepared.request().message();
        List<AgentStepView> steps = prepared.steps();
        AgentResponse draft = outcome.response();

        StepCounter counter = new StepCounter(2);
        if (outcome.parallel()) {
            for (AgentRun run : outcome.runs()) {
                String output = run.response() == null
                        ? "no_response"
                        : run.response().agent().name() + ":" + run.response().toolsUsed().size() + " tools";
                steps.add(agentTraceService.record(
                        ticket.getId(), conversationId, counter.next(), agentTypeFor(run.intent()),
                        "parallel_agent", userMessage, output,
                        run.failed() ? "failed" : "completed", run.latencyMs()));
            }
            for (AgentRun run : outcome.runs()) {
                if (run.response() == null) {
                    continue;
                }
                AgentType runAgent = agentTypeFor(run.intent());
                for (String tool : run.response().toolsUsed()) {
                    steps.add(agentTraceService.record(
                            ticket.getId(), conversationId, counter.next(), runAgent, "tool_call",
                            userMessage, tool, tool, 0));
                }
            }
        } else {
            for (String tool : draft.toolsUsed()) {
                steps.add(agentTraceService.record(
                        ticket.getId(), conversationId, counter.next(), draft.agent(), "tool_call",
                        userMessage, tool, tool, 0));
            }
        }
        steps.add(agentTraceService.record(
                ticket.getId(), conversationId, counter.next(), draft.agent(), "draft_answer",
                userMessage, draft.content(),
                draft.requiresApproval() ? "approval_required" : "answered", agentLatency));

        AgentResponse reviewed = draft;
        if (agentProperties.isReviewerEnabled()) {
            reviewed = reviewWithCorrection(
                    ticket.getId(), conversationId, prepared.context(), draft, steps, counter);
        }

        ticketService.appendMessage(
                ticket.getId(), conversationId, MessageRole.ASSISTANT,
                reviewed.content(), reviewed.citations(), reviewed.agent().name());
        conversationMemoryService.addAssistantMessage(conversationId, reviewed.content());
        conversationService.touch(conversationId, userMessage);
        updateTicketStatus(ticket, prepared.routing().intent(), reviewed);
        llmUsageService.flush(ticket.getId(), conversationId);

        return new ChatResponse(
                conversationId,
                ticket.getTicketNo(),
                prepared.routing().intent(),
                prepared.routing().confidence(),
                prepared.routing().reason(),
                reviewed.content(),
                reviewed.citations(),
                reviewed.requiresApproval(),
                reviewed.approvalNo(),
                reviewed.refundNo(),
                reviewed.toolsUsed(),
                List.copyOf(steps),
                false);
    }

    private AgentResponse reviewWithCorrection(UUID ticketId, String conversationId, AgentContext context,
                                               AgentResponse draft, List<AgentStepView> steps, StepCounter counter) {
        long reviewStarted = System.currentTimeMillis();
        AgentResponse current = draft;
        int round = 0;
        Optional<String> violation = reviewerAgent.violation(context, current);
        while (violation.isPresent() && round < agentProperties.getMaxReviewRounds()
                && reviewerAgent.canRevise()) {
            long reviseStarted = System.currentTimeMillis();
            Optional<String> revised = reviewerAgent.revise(context, current, violation.get());
            if (revised.isEmpty()) {
                break;
            }
            round++;
            current = withContent(current, revised.get());
            long reviseLatency = System.currentTimeMillis() - reviseStarted;
            steps.add(agentTraceService.record(
                    ticketId, conversationId, counter.next(), current.agent(), "review_revision",
                    draft.content(), current.content(), "revised_" + round, reviseLatency));
            violation = reviewerAgent.violation(context, current);
        }
        AgentResponse reviewed = reviewerAgent.review(context, current);
        long reviewLatency = System.currentTimeMillis() - reviewStarted;
        steps.add(agentTraceService.record(
                ticketId, conversationId, counter.next(), AgentType.REVIEWER, "review_answer",
                draft.content(), reviewed.content(),
                reviewed.requiresApproval() ? "approval_required" : "approved", reviewLatency));
        return reviewed;
    }

    private AgentResponse withContent(AgentResponse response, String content) {
        return AgentResponse.builder()
                .agent(response.agent())
                .content(content)
                .citations(response.citations())
                .requiresApproval(response.requiresApproval())
                .approvalNo(response.approvalNo())
                .refundNo(response.refundNo())
                .toolsUsed(response.toolsUsed())
                .guardrailFacts(response.guardrailFacts())
                .build();
    }

    private void emitChunks(String answer, ChatStreamListener listener) {
        if (!StringUtils.hasText(answer)) {
            return;
        }
        for (int i = 0; i < answer.length(); i += STREAM_CHUNK_SIZE) {
            listener.onToken(answer.substring(i, Math.min(answer.length(), i + STREAM_CHUNK_SIZE)));
        }
    }

    private ChatResponse handleHumanHandled(Ticket ticket, String conversationId, ChatRequest request) {
        ticketService.appendMessage(ticket.getId(), conversationId, MessageRole.USER,
                request.message(), List.of(), null);
        int stepNo = agentTraceService.nextStepNo(ticket.getId());
        AgentStepView step = agentTraceService.record(
                ticket.getId(), conversationId, stepNo, AgentType.HUMAN, "human_pending",
                request.message(), "handled_by:" + ticket.getHandledBy(), "handled_by_human", 0);
        conversationService.touch(conversationId, request.message());
        String answer = "当前会话已由人工客服 " + ticket.getHandledBy() + " 接管，请等待人工回复。";
        return new ChatResponse(
                conversationId,
                ticket.getTicketNo(),
                ticket.getIntent(),
                1.0,
                "human_takeover",
                answer,
                List.of(),
                false,
                null,
                null,
                List.of(),
                List.of(step),
                true);
    }

    private DispatchOutcome dispatch(RoutingDecision routing, AgentContext context) {
        return parallelAgentDispatcher.dispatch(
                routing.intent(), routing.parallelIntents(), context, agentsByIntent());
    }

    private Map<Intent, SupportAgent> agentsByIntent() {
        Map<Intent, SupportAgent> agents = new EnumMap<>(Intent.class);
        agents.put(Intent.KNOWLEDGE, knowledgeAgent);
        agents.put(Intent.ORDER, orderAgent);
        agents.put(Intent.REFUND, refundAgent);
        agents.put(Intent.ESCALATION, escalationAgent);
        agents.put(Intent.UNKNOWN, escalationAgent);
        return agents;
    }

    private AgentType agentTypeFor(Intent intent) {
        return switch (intent) {
            case KNOWLEDGE -> AgentType.KNOWLEDGE;
            case ORDER -> AgentType.ORDER;
            case REFUND -> AgentType.REFUND;
            case ESCALATION, UNKNOWN -> AgentType.ESCALATION;
        };
    }

    private void updateTicketStatus(Ticket ticket, Intent intent, AgentResponse response) {
        if (intent == Intent.REFUND) {
            if (response.requiresApproval()) {
                if (ticket.getStatus() == TicketStatus.PENDING || ticket.getStatus() == TicketStatus.IN_PROGRESS) {
                    ticketService.markWaitingApproval(ticket);
                }
                return;
            }
            // Ineligible / duplicate refund requests only advance a brand new ticket; never move
            // an approval-pending or escalated ticket backwards.
            ticketService.markInProgress(ticket);
            return;
        }
        if (intent == Intent.ESCALATION || intent == Intent.UNKNOWN) {
            return;
        }
        // Read-only KNOWLEDGE / ORDER requests never mutate WAITING_APPROVAL or ESCALATED tickets.
        if (ticket.getStatus() == TicketStatus.PENDING) {
            ticketService.markInProgress(ticket);
        }
    }

    private record Prepared(
            String conversationId,
            ChatRequest request,
            RoutingDecision routing,
            Ticket ticket,
            AgentContext context,
            ChatResponse humanResponse,
            List<AgentStepView> steps) {
    }

    private static final class StepCounter {
        private int current;

        private StepCounter(int start) {
            this.current = start;
        }

        private int next() {
            return current++;
        }
    }
}
