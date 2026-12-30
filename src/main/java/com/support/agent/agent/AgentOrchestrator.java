package com.support.agent.agent;

import com.support.agent.agent.ParallelAgentDispatcher.AgentRun;
import com.support.agent.agent.ParallelAgentDispatcher.DispatchOutcome;
import com.support.agent.agent.loop.ToolInvocationCollector;
import com.support.agent.agent.loop.ToolInvocationCollector.ToolInvocation;
import com.support.agent.common.observability.TraceSpans;
import com.support.agent.config.AgentProperties;
import com.support.agent.common.util.OrderNumbers;
import com.support.agent.model.dto.chat.AgentStepView;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.dto.chat.MessageView;
import com.support.agent.model.dto.chat.StreamMeta;
import com.support.agent.model.entity.Conversation;
import com.support.agent.model.entity.RefundRequest;
import com.support.agent.model.entity.Ticket;
import com.support.agent.model.enums.AgentType;
import com.support.agent.model.enums.Intent;
import com.support.agent.model.enums.MessageRole;
import com.support.agent.model.enums.PendingClarification;
import com.support.agent.model.enums.RefundStatus;
import com.support.agent.model.enums.TicketStatus;
import com.support.agent.repository.RefundRequestRepository;
import com.support.agent.service.AgentTraceService;
import com.support.agent.service.ChatIdempotencyService;
import com.support.agent.service.ConversationContextStore;
import com.support.agent.service.ConversationMemoryService;
import com.support.agent.service.ConversationService;
import com.support.agent.service.ConversationTurnLock;
import com.support.agent.service.LlmUsageService;
import com.support.agent.service.TicketService;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

/**
 * Supervisor pipeline:
 *
 * <pre>
 * route intent -> create/attach ticket -> specialist agent -> reviewer -> persist -> respond
 * </pre>
 *
 * Every step is persisted in {@code agent_traces} for auditability. Model calls (routing, agents,
 * reviewer revision) always run outside database transactions; persistence is a short transaction.
 * Turns of the same conversation are serialized by a non-database turn lock and carry a monotonic
 * conversation turn sequence; client message ids make retries idempotent.
 */
@Slf4j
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
    private final ClarificationAgent clarificationAgent;
    private final ReviewerAgent reviewerAgent;
    private final ParallelAgentDispatcher parallelAgentDispatcher;
    private final AgentProperties agentProperties;
    private final LlmUsageService llmUsageService;
    private final ConversationContextStore conversationContextStore;
    private final PlatformTransactionManager transactionManager;
    private final TraceSpans traceSpans;
    private final ChatIdempotencyService chatIdempotencyService;
    private final ConversationTurnLock conversationTurnLock;
    private final RefundRequestRepository refundRequestRepository;

    /**
     * Non-streaming variant: preparation and persistence run in short transactions while routing,
     * agent dispatch and reviewer revision (including all LLM calls) run outside any transaction.
     */
    public ChatResponse chat(ChatRequest request) {
        llmUsageService.begin();
        TurnUsage usage = new TurnUsage();
        ChatIdempotencyService.Reservation reservation = null;
        try {
            reservation = chatIdempotencyService.reserve(request);
            if (reservation.replay()) {
                return reservation.replayResponse();
            }
            ChatIdempotencyService.Reservation activeReservation = reservation;
            return executeLocked(request, () -> chatLocked(request, activeReservation, usage));
        } catch (RuntimeException ex) {
            releaseReservation(reservation);
            throw ex;
        } finally {
            flushUsage(usage.ticketId, usage.conversationId);
            llmUsageService.clear();
        }
    }

    /**
     * Streaming variant: preparation and persistence run in short transactions while routing,
     * agent dispatch (including LLM token streaming) and reviewer revision run outside any
     * database transaction.
     *
     * <p>Only low-risk read-only non-tool-loop answers may stream model tokens directly. Sensitive
     * (REFUND / ESCALATION), tool-loop and parallel paths suppress token streaming until the
     * reviewer has approved the final answer, then emit the final text in fixed chunks. If a
     * directly streamed answer is rewritten by the reviewer, an explicit {@code replace} event is
     * emitted so the client can align with {@code done.answer} and persisted content.</p>
     */
    public ChatResponse chatStreaming(ChatRequest request, ChatStreamListener listener) {
        llmUsageService.begin();
        TurnUsage usage = new TurnUsage();
        ChatIdempotencyService.Reservation reservation = null;
        try {
            reservation = chatIdempotencyService.reserve(request);
            if (reservation.replay()) {
                return replayStreaming(reservation.replayResponse(), listener);
            }
            ChatIdempotencyService.Reservation activeReservation = reservation;
            return executeLocked(request,
                    () -> streamingLocked(request, listener, activeReservation, usage));
        } catch (RuntimeException ex) {
            releaseReservation(reservation);
            throw ex;
        } finally {
            flushUsage(usage.ticketId, usage.conversationId);
            llmUsageService.clear();
        }
    }

    private ChatResponse executeLocked(ChatRequest request, Supplier<ChatResponse> action) {
        if (StringUtils.hasText(request.conversationId())) {
            return conversationTurnLock.execute(request.conversationId(), action);
        }
        return action.get();
    }

    private void releaseReservation(ChatIdempotencyService.Reservation reservation) {
        if (reservation != null && reservation.tracked()) {
            chatIdempotencyService.release(reservation.recordId());
        }
    }

    private ChatResponse chatLocked(ChatRequest request,
                                    ChatIdempotencyService.Reservation reservation,
                                    TurnUsage usage) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        Prepared prepared = prepare(request, null, null, null, tx);
        if (prepared == null) {
            throw new IllegalStateException("Failed to prepare chat request");
        }
        usage.ticketId = prepared.ticket() == null ? null : prepared.ticket().getId();
        usage.conversationId = prepared.conversationId();
        if (prepared.humanResponse() != null) {
            ChatResponse human = prepared.humanResponse();
            appendUserMessageMemoryAfterCommit(prepared.conversationId(), request.message());
            chatIdempotencyService.completeStandalone(
                    reservation.recordId(), prepared.conversationId(), human);
            return human;
        }
        long agentStarted = System.currentTimeMillis();
        DispatchOutcome outcome = dispatchWithSpan(prepared);
        long agentLatency = System.currentTimeMillis() - agentStarted;
        ReviewOutcome reviewOutcome = reviewOutsideTransaction(prepared, outcome);
        Persisted persisted = tx.execute(status -> persistResponse(
                prepared, outcome, agentLatency, reviewOutcome, reservation.recordId()));
        if (persisted == null) {
            throw new IllegalStateException("Failed to persist chat response");
        }
        completeTurn(prepared.conversationId(), request.message(), persisted);
        return persisted.response();
    }

    private ChatResponse streamingLocked(ChatRequest request, ChatStreamListener listener,
                                         ChatIdempotencyService.Reservation reservation,
                                         TurnUsage usage) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        StringBuilder streamedContent = new StringBuilder();
        Long streamDeadlineNanos = System.nanoTime() + agentProperties.getStreamTimeout().toNanos();
        Prepared prepared = prepare(request, listener, streamedContent, streamDeadlineNanos, tx);
        if (prepared == null) {
            throw new IllegalStateException("Failed to prepare chat request");
        }
        usage.ticketId = prepared.ticket() == null ? null : prepared.ticket().getId();
        usage.conversationId = prepared.conversationId();
        if (prepared.humanResponse() != null) {
            ChatResponse human = prepared.humanResponse();
            appendUserMessageMemoryAfterCommit(prepared.conversationId(), request.message());
            chatIdempotencyService.completeStandalone(
                    reservation.recordId(), prepared.conversationId(), human);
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
        DispatchOutcome outcome = dispatchWithSpan(prepared);
        long agentLatency = System.currentTimeMillis() - agentStarted;
        if (!directStreaming && agentProperties.isReviewerEnabled()) {
            listener.onProgress("正在安全审查回复内容");
        }
        ReviewOutcome reviewOutcome = reviewOutsideTransaction(prepared, outcome);
        Persisted persisted = tx.execute(status -> persistResponse(
                prepared, outcome, agentLatency, reviewOutcome, reservation.recordId()));
        if (persisted == null) {
            throw new IllegalStateException("Failed to persist chat response");
        }
        completeTurn(prepared.conversationId(), request.message(), persisted);
        ChatResponse response = persisted.response();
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
    }

    private void appendUserMessageMemoryAfterCommit(String conversationId, String userMessage) {
        try {
            conversationMemoryService.addUserMessage(conversationId, userMessage);
        } catch (RuntimeException ex) {
            log.warn("Failed to update chat memory after human-handled turn; rebuilding: {}",
                    ex.getMessage());
            try {
                rebuildMemoryFromPersisted(conversationId);
            } catch (RuntimeException rebuildEx) {
                log.warn("Failed to rebuild chat memory for {}: {}", conversationId, rebuildEx.getMessage());
            }
        }
    }

    private ChatResponse replayStreaming(ChatResponse response, ChatStreamListener listener) {
        listener.onMeta(new StreamMeta(response.conversationId(), response.ticketNo(),
                response.intent(), response.confidence(), response.routingReason()));
        emitChunks(response.answer(), listener);
        listener.onDone(response);
        return response;
    }

    private void completeTurn(String conversationId, String userMessage, Persisted persisted) {
        ConversationContextState nextState = persisted.contextState();
        ConversationContextState current = conversationContextStore.get(conversationId);
        boolean stale = nextState.turnSeq() < current.turnSeq();
        if (stale) {
            log.warn("Skipping stale conversation context update: conversationId={}, turnSeq={} < {}",
                    conversationId, nextState.turnSeq(), current.turnSeq());
        } else {
            try {
                conversationContextStore.save(conversationId, nextState);
            } catch (RuntimeException ex) {
                log.warn("Failed to save conversation context {}: {}", conversationId, ex.getMessage());
            }
        }
        try {
            if (stale) {
                rebuildMemoryFromPersisted(conversationId);
            } else {
                conversationMemoryService.addTurn(conversationId, userMessage, persisted.response().answer());
            }
        } catch (RuntimeException ex) {
            log.warn("Failed to update chat memory; rebuilding from persisted messages: {}", ex.getMessage());
            try {
                rebuildMemoryFromPersisted(conversationId);
            } catch (RuntimeException rebuildEx) {
                log.warn("Failed to rebuild chat memory for {}: {}", conversationId, rebuildEx.getMessage());
            }
        }
    }

    private void rebuildMemoryFromPersisted(String conversationId) {
        List<ChatMessage> rebuilt = new ArrayList<>();
        for (MessageView message : ticketService.messages(conversationId)) {
            if (!StringUtils.hasText(message.content())) {
                continue;
            }
            if (message.role() == MessageRole.USER) {
                rebuilt.add(UserMessage.from(message.content()));
            } else if (message.role() == MessageRole.ASSISTANT
                    || message.role() == MessageRole.HUMAN_AGENT) {
                rebuilt.add(AiMessage.from(message.content()));
            }
        }
        conversationMemoryService.replaceHistory(conversationId, rebuilt);
    }

    private DispatchOutcome dispatchWithSpan(Prepared prepared) {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("agent.intent", prepared.routing().intent().name());
        tags.put("agent.parallel_intents", String.valueOf(prepared.routing().parallelIntents()));
        tags.put("agent.conversation_id", prepared.conversationId());
        return traceSpans.observe("agent.dispatch", tags,
                () -> dispatch(prepared.routing(), prepared.context()));
    }

    private void flushUsage(UUID ticketId, String conversationId) {
        try {
            llmUsageService.flush(ticketId, conversationId);
        } catch (Exception ex) {
            log.warn("Failed to flush LLM usage: {}", ex.getMessage());
        }
    }

    private Prepared prepare(ChatRequest request, ChatStreamListener listener,
                             StringBuilder streamedContent, Long streamDeadlineNanos,
                             TransactionTemplate tx) {
        ConversationPreparation preparation = tx.execute(status -> prepareConversation(request));
        if (preparation == null) {
            throw new IllegalStateException("Failed to prepare conversation");
        }
        if (preparation.humanResponse() != null) {
            return new Prepared(preparation.conversationId(), request, null, null, null,
                    ConversationContextState.empty().withTurnSeq(preparation.turnSeq()),
                    preparation.humanResponse(), 0, preparation.turnSeq());
        }

        ConversationContextState contextState = conversationContextStore.get(preparation.conversationId());
        String explicitOrderNo = OrderNumbers.extract(request.message()).orElse(null);
        if (StringUtils.hasText(explicitOrderNo)) {
            contextState = contextState.withLastOrderNo(explicitOrderNo);
        }

        // Intent classification may call the LLM; run it outside any database transaction.
        long routeStarted = System.currentTimeMillis();
        RoutingDecision routing = intentClassifier.classify(request.message(), contextState, preparation.history());
        long routeLatency = System.currentTimeMillis() - routeStarted;

        ConversationContextState stateForTurn = contextState;
        Prepared prepared = tx.execute(status -> attachTicket(
                request, preparation, stateForTurn, routing, routeLatency,
                listener, streamedContent, streamDeadlineNanos));
        if (prepared == null) {
            throw new IllegalStateException("Failed to attach ticket");
        }
        return prepared;
    }

    private ConversationPreparation prepareConversation(ChatRequest request) {
        Conversation conversation = conversationService.getOrCreate(request.conversationId(), request.customerNo());
        String conversationId = conversation.getId();
        long turnSeq = conversationService.nextTurnSeq(conversationId);
        List<ChatMessage> history = conversationMemoryService.history(conversationId);

        Optional<Ticket> humanTicket = ticketService.findHumanHandledActiveTicket(conversationId);
        if (humanTicket.isPresent()) {
            ChatResponse human = handleHumanHandled(humanTicket.get(), conversationId, request);
            return new ConversationPreparation(conversationId, List.of(), human, turnSeq);
        }
        // The current user message is only added to durable memory after the reply is persisted;
        // agents still receive a turn history ending with it.
        List<ChatMessage> turnHistory = new ArrayList<>(history);
        turnHistory.add(UserMessage.from(request.message()));
        return new ConversationPreparation(conversationId, List.copyOf(turnHistory), null, turnSeq);
    }

    private Prepared attachTicket(ChatRequest request, ConversationPreparation preparation,
                                  ConversationContextState contextState,
                                  RoutingDecision routing, long routeLatency,
                                  ChatStreamListener listener, StringBuilder streamedContent,
                                  Long streamDeadlineNanos) {
        String conversationId = preparation.conversationId();
        Ticket ticket = ticketService.findOrCreateActiveTicket(
                conversationId, request.customerNo(), routing.intent(), request.message());

        Consumer<String> tokenSink = null;
        if (listener != null && isSafeToStreamDirectly(routing.intent(), routing.parallelIntents())) {
            tokenSink = token -> {
                if (StringUtils.hasText(token)) {
                    streamedContent.append(token);
                    listener.onToken(token);
                }
            };
        }
        Consumer<String> progressSink = listener == null ? null : listener::onProgress;
        AgentContext context = AgentContext.builder()
                .conversationId(conversationId)
                .customerNo(request.customerNo())
                .userMessage(request.message())
                .lastOrderNo(contextState.lastOrderNo())
                .pendingClarification(contextState.pendingClarification())
                .pendingRefundAmount(contextState.pendingRefundAmount())
                .intent(routing.intent())
                .confidence(routing.confidence())
                .routingReason(routing.reason())
                .ticketId(ticket.getId())
                .ticketNo(ticket.getTicketNo())
                .history(preparation.history())
                .tokenSink(tokenSink)
                .progressSink(progressSink)
                .streamDeadlineNanos(streamDeadlineNanos)
                .toolInvocationSink(new CopyOnWriteArrayList<>())
                .build();
        return new Prepared(conversationId, request, routing, ticket, context, contextState, null,
                routeLatency, preparation.turnSeq());
    }

    /**
     * Direct model token streaming is allowed for low-risk read-only single-agent answers: KNOWLEDGE
     * (when the tool loop is off) and ORDER (including the tool loop, which streams the final answer
     * through {@link ToolLoopService} when a streaming model is available). Sensitive intents and
     * parallel fan-out are always reviewed first and emitted as final chunks so client text,
     * done.answer and persisted content stay identical.
     */
    boolean isSafeToStreamDirectly(Intent intent, List<Intent> parallelIntents) {
        if (intent != Intent.KNOWLEDGE && intent != Intent.ORDER) {
            return false;
        }
        if (agentProperties.isParallelAgentsEnabled()
                && parallelIntents != null && !parallelIntents.isEmpty()) {
            return false;
        }
        return intent == Intent.ORDER || !agentProperties.isToolLoopEnabled();
    }

    private String progressFor(Intent intent) {
        return switch (intent) {
            case REFUND -> "正在校验退款资格并创建退款草稿";
            case ORDER -> "正在查询订单与物流信息";
            case KNOWLEDGE -> "正在检索知识库资料";
            case ESCALATION -> "正在为您转接人工客服";
            case UNKNOWN -> "正在整理回复";
        };
    }

    private Persisted persistResponse(Prepared prepared, DispatchOutcome outcome, long agentLatency,
                                      ReviewOutcome reviewOutcome, UUID idempotencyRecordId) {
        Ticket ticket = prepared.ticket();
        String conversationId = prepared.conversationId();
        String userMessage = prepared.request().message();
        AgentResponse draft = outcome.response();

        // Lock conversation (then ticket) and write the user message only together with its reply.
        // A failed dispatch therefore leaves neither an orphan user message nor a memory entry.
        conversationService.touch(conversationId, userMessage);
        AgentTraceService.TraceTurn turn = agentTraceService.allocateTurn(ticket.getId());
        int turnNo = turn.turnNo();
        List<AgentStepView> steps = new ArrayList<>();
        StepCounter counter = new StepCounter(turn.startStepNo());
        ticketService.appendMessage(
                ticket.getId(), conversationId, MessageRole.USER, userMessage, List.of(), null);
        steps.add(agentTraceService.record(
                ticket.getId(), conversationId, turnNo, counter.next(), AgentType.SUPERVISOR, "classify_intent",
                userMessage, prepared.routing().intent().name(), prepared.routing().intent().name(),
                prepared.routeLatencyMs()));

        List<ToolInvocation> capturedInvocations = prepared.context().capturedToolInvocations();
        Set<ToolInvocation> consumedActual = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<String> reportedToolCalls = new LinkedHashSet<>(draft.toolsUsed());
        List<ToolInvocation> unconsumedInvocations = new ArrayList<>();
        long primaryToolLatencyMs = 0L;

        if (outcome.parallel()) {
            for (AgentRun run : outcome.runs()) {
                String output = run.response() == null
                        ? "no_response"
                        : run.response().agent().name() + ":" + run.response().toolsUsed().size() + " tools";
                steps.add(agentTraceService.record(
                        ticket.getId(), conversationId, turnNo, counter.next(), agentTypeFor(run.intent()),
                        "parallel_agent", userMessage, output,
                        run.failed() ? "failed" : "completed", run.latencyMs()));
            }
            for (int runIndex = 0; runIndex < outcome.runs().size(); runIndex++) {
                AgentRun run = outcome.runs().get(runIndex);
                if (run.response() == null) {
                    continue;
                }
                AgentType runAgent = agentTypeFor(run.intent());
                for (String tool : run.response().toolsUsed()) {
                    ToolInvocation actual = findActualTool(capturedInvocations, consumedActual, tool);
                    long latencyMs = actual != null ? actual.latencyMs() : 0L;
                    if (runIndex == 0) {
                        primaryToolLatencyMs += latencyMs;
                    }
                    steps.add(agentTraceService.record(
                            ticket.getId(), conversationId, turnNo, counter.next(), runAgent, "tool_call",
                            userMessage, actual != null ? actual.resultSummary() : tool, tool, latencyMs));
                }
            }
        } else {
            for (String tool : draft.toolsUsed()) {
                ToolInvocation actual = findActualTool(capturedInvocations, consumedActual, tool);
                long latencyMs = actual != null ? actual.latencyMs() : 0L;
                primaryToolLatencyMs += latencyMs;
                steps.add(agentTraceService.record(
                        ticket.getId(), conversationId, turnNo, counter.next(), draft.agent(), "tool_call",
                        userMessage, actual != null ? actual.resultSummary() : tool, tool, latencyMs));
            }
        }
        // Report tool executions that actually happened even if the agent fell back after them.
        for (ToolInvocation invocation : capturedInvocations) {
            if (consumedActual.contains(invocation)) {
                continue;
            }
            String call = ToolInvocationCollector.formatToolCall(invocation);
            if (isReportedToolCall(reportedToolCalls, invocation)) {
                continue;
            }
            AgentType invocationAgent = invocation.intent() != null
                    ? agentTypeFor(invocation.intent())
                    : draft.agent();
            steps.add(agentTraceService.record(
                    ticket.getId(), conversationId, turnNo, counter.next(), invocationAgent, "tool_call",
                    userMessage, invocation.resultSummary(), call, invocation.latencyMs()));
            if (invocation.intent() == null || invocation.intent() == prepared.routing().intent()) {
                primaryToolLatencyMs += invocation.latencyMs();
            }
            unconsumedInvocations.add(invocation);
        }
        long primaryRunLatencyMs = outcome.runs().isEmpty()
                ? agentLatency
                : outcome.runs().get(0).latencyMs();
        long draftLatencyMs = Math.max(0L, primaryRunLatencyMs - primaryToolLatencyMs);
        steps.add(agentTraceService.record(
                ticket.getId(), conversationId, turnNo, counter.next(), draft.agent(), "draft_answer",
                userMessage, draft.content(),
                draft.requiresApproval() ? "approval_required" : "answered", draftLatencyMs));

        // Reviewer model calls and deterministic guards already ran outside the transaction; the
        // short persistence transaction only re-verifies sensitive facts and writes the outcome.
        for (ReviewStep reviewStep : reviewOutcome.steps()) {
            steps.add(agentTraceService.record(
                    ticket.getId(), conversationId, turnNo, counter.next(),
                    reviewStep.agent(), reviewStep.action(), reviewStep.inputSummary(),
                    reviewStep.outputSummary(), reviewStep.decision(), reviewStep.latencyMs()));
        }
        AgentResponse reviewed = verifySensitiveFacts(reviewOutcome.reviewed());
        List<String> effectiveToolsUsed = mergeToolsUsed(reviewed.toolsUsed(), unconsumedInvocations);

        ticketService.appendMessage(
                ticket.getId(), conversationId, MessageRole.ASSISTANT,
                reviewed.content(), reviewed.citations(), reviewed.agent().name());
        updateTicketStatus(ticket, prepared.routing().intent(), reviewed);

        ConversationContextState nextState = nextContextState(prepared, ticket, reviewed);
        ChatResponse response = new ChatResponse(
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
                effectiveToolsUsed,
                List.copyOf(steps),
                false);
        chatIdempotencyService.completeInTransaction(idempotencyRecordId, conversationId, response);
        return new Persisted(response, nextState);
    }

    /**
     * Re-checks sensitive refund facts at commit time. If the draft amount or status changed while
     * the reply was being generated/reviewed, the response is replaced with conservative wording
     * instead of persisting stale approval facts.
     */
    private AgentResponse verifySensitiveFacts(AgentResponse reviewed) {
        GuardrailFacts facts = reviewed.guardrailFacts();
        if (facts == null || !facts.refundDraftCreated() || !StringUtils.hasText(facts.refundDraftNo())) {
            return reviewed;
        }
        RefundRequest refund = refundRequestRepository
                .findByRefundNoForUpdate(facts.refundDraftNo()).orElse(null);
        if (refund == null) {
            return sensitiveFactResponse(reviewed, facts,
                    "退款申请状态已变化，请刷新后查看最新审批进度。", false, facts.refundAmount());
        }
        boolean amountMatches = facts.refundAmount() == null
                ? refund.getAmount() == null
                : refund.getAmount() != null && facts.refundAmount().compareTo(refund.getAmount()) == 0;
        boolean pendingApproval = refund.getStatus() == RefundStatus.PENDING_APPROVAL;
        if (amountMatches && pendingApproval) {
            return reviewed;
        }
        String content = amountMatches
                ? "退款申请状态已更新，请刷新后查看最新审批与退款进度。"
                : "退款申请金额已更新，请以审批单显示的金额为准。";
        return sensitiveFactResponse(reviewed, facts, content,
                pendingApproval && reviewed.requiresApproval(), refund.getAmount());
    }

    private AgentResponse sensitiveFactResponse(AgentResponse reviewed, GuardrailFacts facts,
                                                String content, boolean requiresApproval,
                                                java.math.BigDecimal actualAmount) {
        GuardrailFacts updatedFacts = GuardrailFacts.builder()
                .refundDraftCreated(true)
                .refundDraftNo(StringUtils.hasText(reviewed.refundNo())
                        ? reviewed.refundNo() : facts.refundDraftNo())
                .approvalNo(StringUtils.hasText(reviewed.approvalNo())
                        ? reviewed.approvalNo() : facts.approvalNo())
                .refundAmount(actualAmount)
                .refundExecuted(false)
                .confirmedOrderNos(facts.confirmedOrderNos())
                .build();
        return AgentResponse.builder()
                .agent(reviewed.agent())
                .content(content)
                .citations(reviewed.citations())
                .requiresApproval(requiresApproval)
                .approvalNo(reviewed.approvalNo())
                .refundNo(reviewed.refundNo())
                .toolsUsed(reviewed.toolsUsed())
                .guardrailFacts(updatedFacts)
                .pendingClarification(reviewed.pendingClarification())
                .pendingRefundAmount(reviewed.pendingRefundAmount())
                .build();
    }

    private ToolInvocation findActualTool(List<ToolInvocation> captured, Set<ToolInvocation> consumed, String tool) {
        for (ToolInvocation invocation : captured) {
            if (!consumed.contains(invocation) && toolMatches(tool, invocation)) {
                consumed.add(invocation);
                return invocation;
            }
        }
        return null;
    }

    private boolean isReportedToolCall(Set<String> reportedToolCalls, ToolInvocation invocation) {
        for (String reported : reportedToolCalls) {
            if (toolMatches(reported, invocation)) {
                return true;
            }
        }
        return false;
    }

    private boolean toolMatches(String tool, ToolInvocation invocation) {
        if (!StringUtils.hasText(tool)) {
            return false;
        }
        if (ToolInvocationCollector.formatToolCall(invocation).equals(tool)) {
            return true;
        }
        return !tool.contains("(") && invocation.name().equals(tool);
    }

    private List<String> mergeToolsUsed(List<String> baseTools, List<ToolInvocation> unconsumedInvocations) {
        LinkedHashSet<String> merged = new LinkedHashSet<>(baseTools);
        for (ToolInvocation invocation : unconsumedInvocations) {
            if (!isReportedToolCall(merged, invocation)) {
                merged.add(ToolInvocationCollector.formatToolCall(invocation));
            }
        }
        return List.copyOf(merged);
    }

    private ConversationContextState nextContextState(Prepared prepared, Ticket ticket, AgentResponse reviewed) {
        ConversationContextState current = prepared.contextState();
        String lastOrderNo = current.lastOrderNo();
        GuardrailFacts facts = reviewed.guardrailFacts();
        if (facts != null && !facts.confirmedOrderNos().isEmpty()) {
            lastOrderNo = facts.confirmedOrderNos().get(facts.confirmedOrderNos().size() - 1);
        }
        Intent intent = prepared.routing().intent();
        Intent lastIntent = intent == Intent.UNKNOWN ? current.lastIntent() : intent;
        PendingClarification pending = reviewed.pendingClarification();
        return current
                .withLastOrderNo(lastOrderNo)
                .withLastIntent(lastIntent)
                .withPendingClarification(pending)
                .withPendingRefundAmount(reviewed.pendingRefundAmount())
                .withActiveTicket(ticket.getIntent(), ticket.getId().toString())
                .withTurnSeq(prepared.turnSeq());
    }

    private ReviewOutcome reviewOutsideTransaction(Prepared prepared, DispatchOutcome outcome) {
        AgentResponse draft = outcome.response();
        if (!agentProperties.isReviewerEnabled()) {
            return new ReviewOutcome(draft, List.of());
        }
        long reviewStarted = System.currentTimeMillis();
        AgentResponse current = draft;
        int round = 0;
        List<ReviewStep> steps = new ArrayList<>();
        AgentContext reviewContext = prepared.context().withAdditionalIntents(outcome.effectiveIntents());
        Optional<String> violation = reviewerAgent.violation(reviewContext, current);
        while (violation.isPresent() && round < agentProperties.getMaxReviewRounds()
                && reviewerAgent.canRevise()) {
            long reviseStarted = System.currentTimeMillis();
            Optional<String> revised = reviewerAgent.revise(reviewContext, current, violation.get());
            if (revised.isEmpty()) {
                break;
            }
            round++;
            AgentResponse previous = current;
            current = withContent(current, revised.get());
            long reviseLatency = System.currentTimeMillis() - reviseStarted;
            steps.add(new ReviewStep(current.agent(), "review_revision", previous.content(),
                    current.content(), "revised_" + round, reviseLatency));
            violation = reviewerAgent.violation(reviewContext, current);
        }
        AgentResponse reviewed = reviewerAgent.review(reviewContext, current);
        long reviewLatency = System.currentTimeMillis() - reviewStarted;
        steps.add(new ReviewStep(AgentType.REVIEWER, "review_answer", current.content(),
                reviewed.content(), reviewed.requiresApproval() ? "approval_required" : "approved",
                reviewLatency));
        return new ReviewOutcome(reviewed, steps);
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
                .pendingClarification(response.pendingClarification())
                .pendingRefundAmount(response.pendingRefundAmount())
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
        conversationService.touch(conversationId, request.message());
        ticketService.appendMessage(ticket.getId(), conversationId, MessageRole.USER,
                request.message(), List.of(), null);
        AgentStepView step = agentTraceService.recordNext(
                ticket.getId(), conversationId, AgentType.HUMAN, "human_pending",
                request.message(), "handled_by:" + ticket.getHandledBy(), "handled_by_human", 0);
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
        agents.put(Intent.UNKNOWN, clarificationAgent);
        return agents;
    }

    private AgentType agentTypeFor(Intent intent) {
        return switch (intent) {
            case KNOWLEDGE -> AgentType.KNOWLEDGE;
            case ORDER -> AgentType.ORDER;
            case REFUND -> AgentType.REFUND;
            case ESCALATION -> AgentType.ESCALATION;
            case UNKNOWN -> AgentType.UNKNOWN;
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
        if (intent == Intent.ESCALATION) {
            return;
        }
        // Read-only KNOWLEDGE / ORDER / UNKNOWN requests never mutate WAITING_APPROVAL or ESCALATED tickets.
        if (ticket.getStatus() == TicketStatus.PENDING) {
            ticketService.markInProgress(ticket);
        }
    }

    private record ConversationPreparation(
            String conversationId,
            List<ChatMessage> history,
            ChatResponse humanResponse,
            long turnSeq) {
    }

    private record Prepared(
            String conversationId,
            ChatRequest request,
            RoutingDecision routing,
            Ticket ticket,
            AgentContext context,
            ConversationContextState contextState,
            ChatResponse humanResponse,
            long routeLatencyMs,
            long turnSeq) {
    }

    private record Persisted(ChatResponse response, ConversationContextState contextState) {
    }

    private record ReviewStep(
            AgentType agent,
            String action,
            String inputSummary,
            String outputSummary,
            String decision,
            long latencyMs) {
    }

    private record ReviewOutcome(AgentResponse reviewed, List<ReviewStep> steps) {
    }

    private static final class TurnUsage {
        private UUID ticketId;
        private String conversationId;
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
