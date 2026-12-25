package com.support.agent.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.common.exception.BusinessException;
import com.support.agent.common.exception.TicketTransitionException;
import com.support.agent.model.dto.approval.ApprovalView;
import com.support.agent.model.dto.chat.AgentStepView;
import com.support.agent.model.dto.chat.Citation;
import com.support.agent.model.dto.chat.MessageView;
import com.support.agent.model.dto.ticket.CreateTicketRequest;
import com.support.agent.model.dto.ticket.TicketDetailResponse;
import com.support.agent.model.dto.ticket.TicketResponse;
import com.support.agent.model.dto.ticket.UpdateTicketStatusRequest;
import com.support.agent.model.entity.Ticket;
import com.support.agent.model.entity.TicketMessage;
import com.support.agent.model.enums.AgentType;
import com.support.agent.model.enums.Intent;
import com.support.agent.model.enums.MessageRole;
import com.support.agent.model.enums.TicketPriority;
import com.support.agent.model.enums.TicketStatus;
import com.support.agent.repository.AgentTraceRepository;
import com.support.agent.repository.ApprovalRequestRepository;
import com.support.agent.repository.TicketMessageRepository;
import com.support.agent.repository.TicketRepository;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Service
@RequiredArgsConstructor
public class TicketService {

    private static final Logger log = LoggerFactory.getLogger(TicketService.class);
    private static final EnumSet<TicketStatus> ACTIVE_STATUSES = EnumSet.of(
            TicketStatus.PENDING, TicketStatus.IN_PROGRESS, TicketStatus.WAITING_APPROVAL, TicketStatus.ESCALATED);
    private static final EnumSet<TicketStatus> REFUND_TICKET_STATUSES = EnumSet.of(
            TicketStatus.PENDING, TicketStatus.IN_PROGRESS, TicketStatus.WAITING_APPROVAL);
    private static final EnumSet<TicketStatus> ESCALATION_TICKET_STATUSES = EnumSet.of(
            TicketStatus.PENDING, TicketStatus.IN_PROGRESS, TicketStatus.ESCALATED);
    private static final EnumSet<TicketStatus> READONLY_TICKET_STATUSES = EnumSet.of(
            TicketStatus.PENDING, TicketStatus.IN_PROGRESS);
    private static final EnumSet<Intent> ESCALATION_INTENTS = EnumSet.of(Intent.ESCALATION, Intent.UNKNOWN);
    private static final EnumSet<Intent> READONLY_INTENTS = EnumSet.of(Intent.KNOWLEDGE, Intent.ORDER);
    private static final Map<TicketStatus, Set<TicketStatus>> ALLOWED_TRANSITIONS = Map.of(
            TicketStatus.PENDING, EnumSet.of(
                    TicketStatus.IN_PROGRESS, TicketStatus.WAITING_APPROVAL, TicketStatus.ESCALATED,
                    TicketStatus.RESOLVED, TicketStatus.CLOSED),
            TicketStatus.IN_PROGRESS, EnumSet.of(
                    TicketStatus.WAITING_APPROVAL, TicketStatus.ESCALATED,
                    TicketStatus.RESOLVED, TicketStatus.CLOSED),
            TicketStatus.WAITING_APPROVAL, EnumSet.of(
                    TicketStatus.IN_PROGRESS, TicketStatus.ESCALATED,
                    TicketStatus.RESOLVED, TicketStatus.CLOSED),
            TicketStatus.ESCALATED, EnumSet.of(
                    TicketStatus.IN_PROGRESS, TicketStatus.RESOLVED, TicketStatus.CLOSED),
            TicketStatus.RESOLVED, EnumSet.of(TicketStatus.CLOSED),
            TicketStatus.CLOSED, EnumSet.noneOf(TicketStatus.class));
    private static final DateTimeFormatter TICKET_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final TypeReference<List<Citation>> CITATION_LIST = new TypeReference<>() {
    };

    private final TicketRepository ticketRepository;
    private final TicketMessageRepository ticketMessageRepository;
    private final AgentTraceRepository agentTraceRepository;
    private final ApprovalRequestRepository approvalRequestRepository;
    private final ObjectMapper objectMapper;
    private final AgentTraceService agentTraceService;
    private final ConversationService conversationService;
    private final ConversationMemoryService conversationMemoryService;

    /**
     * Finds or creates a ticket for the current intent instead of reusing any active ticket in the
     * conversation. Refund, escalation and read-only consultation tickets are kept separate so one
     * domain's state machine never blocks another domain's transitions.
     */
    @Transactional
    public Ticket findOrCreateActiveTicket(String conversationId, String customerNo, Intent intent, String message) {
        Intent ticketIntent = intent == null ? Intent.UNKNOWN : intent;
        Optional<Ticket> existing = switch (ticketIntent) {
            case REFUND -> ticketRepository
                    .findTopByConversationIdAndCustomerNoAndIntentAndStatusInOrderByCreatedAtDesc(
                            conversationId, customerNo, Intent.REFUND, REFUND_TICKET_STATUSES);
            case ESCALATION, UNKNOWN -> ticketRepository
                    .findTopByConversationIdAndCustomerNoAndIntentInAndStatusInOrderByCreatedAtDesc(
                            conversationId, customerNo, ESCALATION_INTENTS, ESCALATION_TICKET_STATUSES);
            case KNOWLEDGE, ORDER -> ticketRepository
                    .findTopByConversationIdAndCustomerNoAndIntentInAndStatusInOrderByCreatedAtDesc(
                            conversationId, customerNo, READONLY_INTENTS, READONLY_TICKET_STATUSES);
        };
        return existing.orElseGet(() -> {
            Ticket ticket = new Ticket();
            ticket.setTicketNo(nextTicketNo());
            ticket.setConversationId(conversationId);
            ticket.setCustomerNo(customerNo);
            ticket.setSubject(truncate(StringUtils.hasText(message) ? message : "新的客户咨询", 255));
            ticket.setIntent(ticketIntent);
            ticket.setStatus(TicketStatus.PENDING);
            ticket.setPriority(TicketPriority.NORMAL);
            return ticketRepository.save(ticket);
        });
    }

    @Transactional
    public Ticket createTicket(CreateTicketRequest request) {
        Ticket ticket = new Ticket();
        ticket.setTicketNo(nextTicketNo());
        ticket.setConversationId(StringUtils.hasText(request.conversationId())
                ? request.conversationId()
                : "manual-" + UUID.randomUUID());
        ticket.setCustomerNo(request.customerNo());
        ticket.setSubject(request.subject());
        ticket.setIntent(request.intent() == null ? Intent.UNKNOWN : request.intent());
        ticket.setPriority(request.priority() == null ? TicketPriority.NORMAL : request.priority());
        ticket.setStatus(TicketStatus.PENDING);
        ticket = ticketRepository.save(ticket);

        if (StringUtils.hasText(request.description())) {
            appendMessage(ticket.getId(), ticket.getConversationId(), MessageRole.USER,
                    request.description(), List.of(), null);
        }
        return ticket;
    }

    @Transactional
    public TicketMessage appendMessage(UUID ticketId, String conversationId, MessageRole role, String content,
                                       List<Citation> citations, String agentName) {
        TicketMessage message = new TicketMessage();
        message.setTicketId(ticketId);
        message.setConversationId(conversationId);
        message.setRole(role);
        message.setContent(content);
        message.setAgentName(agentName);
        message.setCitations(writeCitations(citations));
        return ticketMessageRepository.save(message);
    }

    @Transactional(readOnly = true)
    public Optional<Ticket> findActiveTicket(String conversationId) {
        return ticketRepository.findTopByConversationIdAndStatusInOrderByCreatedAtDesc(
                conversationId, ACTIVE_STATUSES);
    }

    @Transactional(readOnly = true)
    public Optional<Ticket> findHumanHandledActiveTicket(String conversationId) {
        return ticketRepository.findTopByConversationIdAndHumanHandledTrueAndStatusInOrderByCreatedAtDesc(
                conversationId, ACTIVE_STATUSES);
    }

    @Transactional
    public Ticket takeover(String ticketNo, String operator) {
        Ticket ticket = getByTicketNo(ticketNo);
        if (ticket.getStatus() == TicketStatus.RESOLVED || ticket.getStatus() == TicketStatus.CLOSED) {
            throw BusinessException.invalidState("工单已结束，无法接管: " + ticketNo);
        }
        ticket.setHumanHandled(true);
        ticket.setHandledBy(operator);
        ticket.setAssignee(operator);
        if (ticket.getStatus() == TicketStatus.PENDING || ticket.getStatus() == TicketStatus.ESCALATED) {
            ticket = transition(ticket, TicketStatus.IN_PROGRESS);
        } else {
            ticket = ticketRepository.save(ticket);
        }
        agentTraceService.recordNext(ticket.getId(), ticket.getConversationId(), AgentType.HUMAN,
                "human_takeover", operator, ticketNo, "taken_over", 0);
        return ticket;
    }

    @Transactional
    public MessageView humanReply(String ticketNo, String operator, String content) {
        Ticket ticket = getByTicketNo(ticketNo);
        requireTakeover(ticket, operator);
        TicketMessage message = appendMessage(ticket.getId(), ticket.getConversationId(),
                MessageRole.HUMAN_AGENT, content, List.of(), operator);
        conversationMemoryService.addAssistantMessage(ticket.getConversationId(), content);
        conversationService.touch(ticket.getConversationId(), content);
        agentTraceService.recordNext(ticket.getId(), ticket.getConversationId(), AgentType.HUMAN,
                "human_reply", truncate(content, 500), ticketNo, "replied", 0);
        return toMessageView(message);
    }

    @Transactional
    public Ticket release(String ticketNo, String operator) {
        Ticket ticket = getByTicketNo(ticketNo);
        if (!ticket.isHumanHandled()) {
            throw BusinessException.invalidState("工单当前未由人工接管: " + ticketNo);
        }
        if (StringUtils.hasText(ticket.getHandledBy()) && !ticket.getHandledBy().equals(operator)) {
            throw BusinessException.invalidState("工单已由 " + ticket.getHandledBy() + " 接管");
        }
        ticket.setHumanHandled(false);
        ticket.setHandledBy(null);
        ticket.setAssignee(null);
        ticket = ticketRepository.save(ticket);
        agentTraceService.recordNext(ticket.getId(), ticket.getConversationId(), AgentType.HUMAN,
                "human_release", operator, ticketNo, "released", 0);
        return ticket;
    }

    private void requireTakeover(Ticket ticket, String operator) {
        if (!ticket.isHumanHandled()) {
            throw BusinessException.invalidState("工单尚未人工接管，请先接管工单");
        }
        if (StringUtils.hasText(ticket.getHandledBy()) && !ticket.getHandledBy().equals(operator)) {
            throw BusinessException.invalidState("工单已由 " + ticket.getHandledBy() + " 接管");
        }
    }

    @Transactional
    public Ticket updateStatus(String ticketNo, UpdateTicketStatusRequest request) {
        Ticket ticket = getByTicketNo(ticketNo);
        TicketStatus previous = ticket.getStatus();
        if (StringUtils.hasText(request.assignee())) {
            ticket.setAssignee(request.assignee());
        }
        if (StringUtils.hasText(request.resolution())) {
            ticket.setResolution(request.resolution());
        }
        Ticket updated = transition(ticket, request.status());
        if (previous != updated.getStatus()) {
            agentTraceService.recordNext(updated.getId(), updated.getConversationId(), AgentType.HUMAN,
                    "status_change", previous.name(), updated.getStatus().name(), "status_changed", 0);
        }
        return updated;
    }

    /**
     * Validates and applies a ticket status transition. Keeps every status change (agent, approval
     * and admin paths) inside the same explicit state machine.
     */
    public void validateTransition(Ticket ticket, TicketStatus target) {
        if (ticket == null) {
            throw BusinessException.badRequest("工单不能为空");
        }
        if (target == null) {
            throw BusinessException.badRequest("目标状态不能为空");
        }
        if (ticket.getStatus() == target) {
            return;
        }
        Set<TicketStatus> allowed = ALLOWED_TRANSITIONS.getOrDefault(ticket.getStatus(), Set.of());
        if (!allowed.contains(target)) {
            throw new TicketTransitionException(
                    "工单状态不允许从 " + ticket.getStatus() + " 变更为 " + target);
        }
    }

    @Transactional
    public Ticket transition(Ticket ticket, TicketStatus target) {
        validateTransition(ticket, target);
        if (ticket.getStatus() != target) {
            ticket.setStatus(target);
            if (target == TicketStatus.RESOLVED || target == TicketStatus.CLOSED) {
                ticket.setClosedAt(Instant.now());
            }
        }
        return ticketRepository.save(ticket);
    }

    @Transactional
    public Ticket transition(UUID ticketId, TicketStatus target) {
        Ticket ticket = ticketRepository.findById(ticketId)
                .orElseThrow(() -> BusinessException.notFound("工单不存在: " + ticketId));
        return transition(ticket, target);
    }

    @Transactional
    public void markWaitingApproval(Ticket ticket) {
        transition(ticket, TicketStatus.WAITING_APPROVAL);
    }

    @Transactional
    public void markEscalated(Ticket ticket) {
        ticket.setPriority(TicketPriority.HIGH);
        ticket.setAssignee("human-queue");
        transition(ticket, TicketStatus.ESCALATED);
    }

    @Transactional
    public void markInProgress(Ticket ticket) {
        if (ticket.getStatus() == TicketStatus.PENDING) {
            transition(ticket, TicketStatus.IN_PROGRESS);
        }
    }

    @Transactional(readOnly = true)
    public Ticket getByTicketNo(String ticketNo) {
        return ticketRepository.findByTicketNo(ticketNo)
                .orElseThrow(() -> BusinessException.notFound("工单不存在: " + ticketNo));
    }

    @Transactional(readOnly = true)
    public Ticket getById(UUID ticketId) {
        return ticketRepository.findById(ticketId)
                .orElseThrow(() -> BusinessException.notFound("工单不存在: " + ticketId));
    }

    @Transactional(readOnly = true)
    public Page<TicketResponse> list(TicketStatus status, String customerNo, Pageable pageable) {
        Page<Ticket> page;
        if (status != null) {
            page = ticketRepository.findByStatus(status, pageable);
        } else if (StringUtils.hasText(customerNo)) {
            page = ticketRepository.findByCustomerNo(customerNo, pageable);
        } else {
            page = ticketRepository.findAll(pageable);
        }
        return page.map(TicketResponse::from);
    }

    @Transactional(readOnly = true)
    public Map<String, Long> statusCounts() {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (TicketStatus status : TicketStatus.values()) {
            counts.put(status.name(), ticketRepository.countByStatus(status));
        }
        counts.put("TOTAL", ticketRepository.count());
        return counts;
    }

    @Transactional(readOnly = true)
    public List<MessageView> messages(String conversationId) {
        return ticketMessageRepository.findByConversationIdOrderByCreatedAtAsc(conversationId).stream()
                .map(this::toMessageView)
                .toList();
    }

    @Transactional(readOnly = true)
    public TicketDetailResponse detail(String ticketNo) {
        Ticket ticket = getByTicketNo(ticketNo);
        List<MessageView> messages = ticketMessageRepository.findByTicketIdOrderByCreatedAtAsc(ticket.getId()).stream()
                .map(this::toMessageView)
                .toList();
        List<AgentStepView> traces = agentTraceRepository.findByTicketIdOrderByStepNoAsc(ticket.getId()).stream()
                .map(trace -> new AgentStepView(
                        trace.getAgent(), trace.getAction(), trace.getDecision(),
                        trace.getLatencyMs() == null ? 0L : trace.getLatencyMs()))
                .toList();
        List<ApprovalView> approvals = approvalRequestRepository.findByTicketIdOrderByCreatedAtDesc(ticket.getId())
                .stream()
                .map(ApprovalView::from)
                .toList();
        return new TicketDetailResponse(TicketResponse.from(ticket), messages, traces, approvals);
    }

    public MessageView toMessageView(TicketMessage message) {
        return new MessageView(
                message.getId(),
                message.getRole(),
                message.getContent(),
                message.getAgentName(),
                readCitations(message.getCitations()),
                message.getCreatedAt());
    }

    private String writeCitations(List<Citation> citations) {
        if (citations == null || citations.isEmpty()) {
            return "[]";
        }
        try {
            return objectMapper.writeValueAsString(citations);
        } catch (JsonProcessingException ex) {
            log.warn("Failed to serialize citations", ex);
            return "[]";
        }
    }

    private List<Citation> readCitations(String json) {
        if (!StringUtils.hasText(json)) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, CITATION_LIST);
        } catch (JsonProcessingException ex) {
            log.warn("Failed to deserialize citations", ex);
            return List.of();
        }
    }

    private String nextTicketNo() {
        for (int attempt = 0; attempt < 10; attempt++) {
            String candidate = "T" + LocalDate.now().format(TICKET_DATE) + "-"
                    + Integer.toString(ThreadLocalRandom.current().nextInt(100000, 1000000));
            if (!ticketRepository.existsByTicketNo(candidate)) {
                return candidate;
            }
        }
        throw BusinessException.invalidState("无法生成唯一工单号，请重试");
    }

    private String truncate(String text, int maxLength) {
        return text.length() <= maxLength ? text : text.substring(0, maxLength);
    }
}
