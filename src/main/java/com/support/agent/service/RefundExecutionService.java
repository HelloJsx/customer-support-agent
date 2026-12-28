package com.support.agent.service;

import com.support.agent.common.exception.BusinessException;
import com.support.agent.model.entity.CustomerOrder;
import com.support.agent.model.entity.RefundRequest;
import com.support.agent.model.entity.Ticket;
import com.support.agent.model.enums.AgentType;
import com.support.agent.model.enums.MessageRole;
import com.support.agent.model.enums.OrderStatus;
import com.support.agent.model.enums.RefundStatus;
import com.support.agent.model.enums.TicketPriority;
import com.support.agent.model.enums.TicketStatus;
import com.support.agent.payment.RefundGatewayRequest;
import com.support.agent.payment.RefundGatewayResult;
import com.support.agent.repository.CustomerOrderRepository;
import com.support.agent.repository.RefundRequestRepository;
import com.support.agent.repository.TicketRepository;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

/**
 * Advances an approved refund through the execution state machine. The gateway call itself happens
 * outside the database transaction in {@link RefundOutboxProcessor}; this service only guards and
 * persists state transitions.
 */
@Service
@RequiredArgsConstructor
public class RefundExecutionService {

    private static final String FAILURE_MESSAGE_PREFIX = "退款执行失败：";
    private static final String SUCCESS_MESSAGE_PREFIX = "退款已执行：";

    private final RefundRequestRepository refundRepository;
    private final CustomerOrderRepository orderRepository;
    private final TicketRepository ticketRepository;
    private final TicketService ticketService;
    private final AgentTraceService agentTraceService;

    /**
     * Moves an APPROVED refund into EXECUTING. Returns empty when the refund was already executed,
     * allowing callers to treat duplicate events idempotently.
     */
    @Transactional
    public Optional<RefundGatewayRequest> startExecution(String refundNo) {
        RefundRequest refund = refundRepository.findByRefundNoForUpdate(refundNo)
                .orElseThrow(() -> BusinessException.notFound("退款申请不存在: " + refundNo));
        if (refund.getStatus() == RefundStatus.EXECUTED) {
            return Optional.empty();
        }
        if (refund.getStatus() != RefundStatus.APPROVED && refund.getStatus() != RefundStatus.EXECUTING) {
            throw BusinessException.invalidState(
                    "退款单状态不允许执行: " + refundNo + " / " + refund.getStatus());
        }
        if (refund.getStatus() == RefundStatus.APPROVED) {
            refund.setStatus(RefundStatus.EXECUTING);
            refund.setFailureReason(null);
            refundRepository.save(refund);
        }
        CustomerOrder order = orderRepository.findByOrderNo(refund.getOrderNo())
                .orElseThrow(() -> BusinessException.notFound("未查询到订单: " + refund.getOrderNo()));
        if (refund.getAmount() == null || refund.getAmount().compareTo(java.math.BigDecimal.ZERO) <= 0
                || refund.getAmount().compareTo(order.getTotalAmount()) > 0) {
            throw BusinessException.invalidState("退款金额超出订单可退范围，拒绝执行: " + refundNo);
        }
        if (!order.getCustomerNo().equals(refund.getCustomerNo())) {
            throw BusinessException.invalidState("退款申请与订单归属不一致，拒绝执行: " + refundNo);
        }
        String currency = StringUtils.hasText(order.getCurrency()) ? order.getCurrency() : "CNY";
        return Optional.of(new RefundGatewayRequest(
                refund.getRefundNo(),
                refund.getOrderNo(),
                refund.getCustomerNo(),
                refund.getAmount(),
                currency,
                refund.getReason(),
                refund.getRefundNo()));
    }

    @Transactional
    public void completeExecution(String refundNo, RefundGatewayResult result) {
        RefundRequest refund = refundRepository.findByRefundNoForUpdate(refundNo)
                .orElseThrow(() -> BusinessException.notFound("退款申请不存在: " + refundNo));
        if (refund.getStatus() == RefundStatus.EXECUTED) {
            return;
        }
        refund.setStatus(RefundStatus.EXECUTED);
        refund.setExternalRefundNo(result.externalRefundNo());
        refund.setExecutedAt(Instant.now());
        refund.setFailureReason(null);
        refundRepository.saveAndFlush(refund);

        orderRepository.findByOrderNo(refund.getOrderNo()).ifPresent(order -> {
            java.math.BigDecimal executedTotal = refundRepository.sumAmountByOrderNoAndStatus(
                    refund.getOrderNo(), RefundStatus.EXECUTED);
            boolean fullyRefunded = executedTotal != null
                    && executedTotal.compareTo(order.getTotalAmount()) >= 0;
            order.setStatus(fullyRefunded ? OrderStatus.REFUNDED : OrderStatus.PARTIALLY_REFUNDED);
            orderRepository.save(order);
        });

        ticketRepository.findById(refund.getTicketId()).ifPresent(ticket -> {
            ticket.setResolution(SUCCESS_MESSAGE_PREFIX + refund.getRefundNo()
                    + " / ¥" + refund.getAmount());
            if (ticket.getStatus() != TicketStatus.RESOLVED && ticket.getStatus() != TicketStatus.CLOSED) {
                ticketService.transition(ticket, TicketStatus.RESOLVED);
            }
            ticketService.appendMessage(
                    ticket.getId(),
                    ticket.getConversationId(),
                    MessageRole.SYSTEM,
                    SUCCESS_MESSAGE_PREFIX + "退款单号 " + refund.getRefundNo()
                            + "，金额 ¥" + refund.getAmount()
                            + " 已原路退回，预计 1-3 个工作日到账（以实际到账为准）。",
                    List.of(),
                    "refund-execution");
            agentTraceService.recordNext(
                    ticket.getId(), ticket.getConversationId(), AgentType.REFUND,
                    "refund_execute", refund.getRefundNo(),
                    "EXECUTED / externalRefundNo=" + result.externalRefundNo(),
                    "executed", 0);
        });
    }

    @Transactional
    public void recordFailure(String refundNo, String reason, boolean finalFailure) {
        String safeReason = StringUtils.hasText(reason) ? reason : "未知错误";
        RefundRequest refund = refundRepository.findByRefundNoForUpdate(refundNo)
                .orElseThrow(() -> BusinessException.notFound("退款申请不存在: " + refundNo));
        if (refund.getStatus() == RefundStatus.EXECUTED) {
            return;
        }
        refund.setFailureReason(truncate(FAILURE_MESSAGE_PREFIX + safeReason, 500));
        if (finalFailure) {
            refund.setStatus(RefundStatus.FAILED);
        }
        refundRepository.save(refund);
        if (!finalFailure) {
            return;
        }
        ticketRepository.findById(refund.getTicketId()).ifPresent(ticket -> {
            ticketService.appendMessage(
                    ticket.getId(),
                    ticket.getConversationId(),
                    MessageRole.SYSTEM,
                    FAILURE_MESSAGE_PREFIX + "退款单号 " + refund.getRefundNo()
                            + "，原因：" + safeReason + "，已转人工处理。",
                    List.of(),
                    "refund-execution");
            if (ticket.getStatus() != TicketStatus.RESOLVED
                    && ticket.getStatus() != TicketStatus.CLOSED
                    && ticket.getStatus() != TicketStatus.ESCALATED) {
                ticket.setPriority(TicketPriority.HIGH);
                ticket.setAssignee("human-queue");
                ticketService.transition(ticket, TicketStatus.ESCALATED);
            }
            agentTraceService.recordNext(
                    ticket.getId(), ticket.getConversationId(), AgentType.REFUND,
                    "refund_execute", refund.getRefundNo(), "FAILED: " + safeReason,
                    "failed", 0);
        });
    }

    private String truncate(String text, int maxLength) {
        return text.length() <= maxLength ? text : text.substring(0, maxLength);
    }
}
