package com.support.agent.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.common.exception.BusinessException;
import com.support.agent.model.dto.approval.ApprovalDecisionRequest;
import com.support.agent.model.dto.approval.ApprovalView;
import com.support.agent.model.entity.ApprovalRequest;
import com.support.agent.model.entity.Ticket;
import com.support.agent.model.enums.ApprovalActionType;
import com.support.agent.model.enums.ApprovalStatus;
import com.support.agent.model.enums.MessageRole;
import com.support.agent.model.enums.TicketStatus;
import com.support.agent.repository.ApprovalRequestRepository;
import com.support.agent.repository.TicketRepository;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

/**
 * Human-in-the-loop approval workflow. Sensitive effects are only applied after an explicit
 * approval decision.
 */
@Service
@RequiredArgsConstructor
public class ApprovalService {

    private static final Logger log = LoggerFactory.getLogger(ApprovalService.class);
    private static final DateTimeFormatter APPROVAL_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final ApprovalRequestRepository approvalRepository;
    private final TicketRepository ticketRepository;
    private final TicketService ticketService;
    private final List<ApprovalActionHandler> actionHandlers;
    private final ObjectMapper objectMapper;

    @Transactional
    public ApprovalRequest request(ApprovalActionType actionType, UUID ticketId, String conversationId,
                                   String summary, Map<String, Object> payload, String requestedBy) {
        ApprovalRequest request = new ApprovalRequest();
        request.setApprovalNo(nextApprovalNo());
        request.setTicketId(ticketId);
        request.setConversationId(conversationId);
        request.setActionType(actionType);
        request.setSummary(summary);
        request.setPayload(writePayload(payload));
        request.setStatus(ApprovalStatus.PENDING);
        request.setRequestedBy(requestedBy);
        return approvalRepository.save(request);
    }

    @Transactional
    public ApprovalView decide(String approvalNo, ApprovalDecisionRequest decision) {
        // Pessimistic row lock serializes concurrent decisions so a sensitive action can only
        // ever execute once even when two approvers click at the same time.
        ApprovalRequest request = approvalRepository.findByApprovalNoForUpdate(approvalNo)
                .orElseThrow(() -> BusinessException.notFound("审批单不存在: " + approvalNo));
        if (request.getStatus() != ApprovalStatus.PENDING) {
            throw BusinessException.invalidState("审批单已处理: " + approvalNo);
        }

        boolean approved = Boolean.TRUE.equals(decision.approved());
        ApprovalActionHandler handler = handlerFor(request.getActionType());
        request.setStatus(approved ? ApprovalStatus.APPROVED : ApprovalStatus.REJECTED);
        request.setDecidedBy(decision.decidedBy());
        request.setDecidedAt(Instant.now());
        request.setComment(decision.comment());
        approvalRepository.save(request);

        handler.apply(request, approved);
        updateTicket(request, approved, decision);
        return ApprovalView.from(request);
    }

    private ApprovalActionHandler handlerFor(ApprovalActionType actionType) {
        return actionHandlers.stream()
                .filter(handler -> handler.actionType() == actionType)
                .findFirst()
                .orElseThrow(() -> BusinessException.invalidState("暂不支持的审批动作: " + actionType));
    }

    @Transactional(readOnly = true)
    public ApprovalView get(String approvalNo) {
        return approvalRepository.findByApprovalNo(approvalNo)
                .map(ApprovalView::from)
                .orElseThrow(() -> BusinessException.notFound("审批单不存在: " + approvalNo));
    }

    @Transactional(readOnly = true)
    public Page<ApprovalView> list(ApprovalStatus status, Pageable pageable) {
        Page<ApprovalRequest> page = status == null
                ? approvalRepository.findAll(pageable)
                : approvalRepository.findByStatus(status, pageable);
        return page.map(ApprovalView::from);
    }

    @Transactional(readOnly = true)
    public Page<ApprovalView> listForCustomer(String customerNo, ApprovalStatus status, Pageable pageable) {
        if (!StringUtils.hasText(customerNo)) {
            throw new AccessDeniedException("当前客户凭证未绑定 customerNo");
        }
        Page<ApprovalRequest> page = status == null
                ? approvalRepository.findByCustomerNo(customerNo, pageable)
                : approvalRepository.findByCustomerNoAndStatus(customerNo, status, pageable);
        return page.map(ApprovalView::from);
    }

    @Transactional(readOnly = true)
    public ApprovalView getForCustomer(String approvalNo, String customerNo) {
        ApprovalRequest request = getEntity(approvalNo);
        Ticket ticket = ticketService.getById(request.getTicketId());
        if (!StringUtils.hasText(customerNo) || !customerNo.equals(ticket.getCustomerNo())) {
            throw new AccessDeniedException("无权访问其他客户数据");
        }
        return ApprovalView.from(request);
    }

    @Transactional(readOnly = true)
    public ApprovalRequest getEntity(String approvalNo) {
        return approvalRepository.findByApprovalNo(approvalNo)
                .orElseThrow(() -> BusinessException.notFound("审批单不存在: " + approvalNo));
    }

    @Transactional(readOnly = true)
    public ApprovalRequest getById(UUID id) {
        return approvalRepository.findById(id)
                .orElseThrow(() -> BusinessException.notFound("审批单不存在: " + id));
    }

    private void updateTicket(ApprovalRequest request, boolean approved, ApprovalDecisionRequest decision) {
        ticketRepository.findById(request.getTicketId()).ifPresent(ticket -> {
            String decisionNote = approved
                    ? "人工审批通过：" + request.getSummary() + "（退款处理中）"
                    : "人工审批驳回：" + (decision.comment() == null ? "" : decision.comment());
            if (ticket.getStatus() == TicketStatus.RESOLVED || ticket.getStatus() == TicketStatus.CLOSED) {
                // The ticket was closed while the approval was pending. Keep its terminal state
                // instead of failing and blocking the approval forever; just append the decision.
                String previous = ticket.getResolution();
                ticket.setResolution(StringUtils.hasText(previous)
                        ? previous + "；" + decisionNote
                        : decisionNote);
                ticketRepository.save(ticket);
            } else {
                ticket.setResolution(decisionNote);
                // Approval does not mean execution finished: keep the ticket open until the outbox
                // execution step succeeds or exhausts retries.
                ticketService.transition(ticket, TicketStatus.IN_PROGRESS);
            }
            appendSystemMessage(ticket, approved, request, decision);
        });
    }

    private void appendSystemMessage(Ticket ticket, boolean approved, ApprovalRequest request,
                                     ApprovalDecisionRequest decision) {
        String content = approved
                ? "人工审批通过：" + request.getSummary()
                        + "。退款申请已进入执行队列，正在为您办理退款，预计 1-3 个工作日原路退回（以实际到账为准）。"
                : "人工审批驳回：" + request.getSummary()
                        + (StringUtils.hasText(decision.comment()) ? "，原因：" + decision.comment() : "");
        ticketService.appendMessage(ticket.getId(), ticket.getConversationId(),
                MessageRole.SYSTEM, content, List.of(), "approval-service");
    }

    private String writePayload(Map<String, Object> payload) {
        if (payload == null || payload.isEmpty()) {
            return "{}";
        }
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            log.warn("Failed to serialize approval payload", ex);
            return "{}";
        }
    }

    private String nextApprovalNo() {
        for (int attempt = 0; attempt < 10; attempt++) {
            String candidate = "AP" + LocalDate.now().format(APPROVAL_DATE) + "-"
                    + Integer.toString(ThreadLocalRandom.current().nextInt(100000, 1000000));
            if (!approvalRepository.existsByApprovalNo(candidate)) {
                return candidate;
            }
        }
        throw BusinessException.invalidState("无法生成唯一审批单号，请重试");
    }
}
