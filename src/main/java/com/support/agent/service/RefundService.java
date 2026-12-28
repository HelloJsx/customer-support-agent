package com.support.agent.service;

import com.support.agent.common.exception.BusinessException;
import com.support.agent.common.exception.RefundRejectionException;
import com.support.agent.model.dto.refund.RefundDraftView;
import com.support.agent.model.dto.refund.RefundEligibilityView;
import com.support.agent.model.entity.ApprovalRequest;
import com.support.agent.model.entity.CustomerOrder;
import com.support.agent.model.entity.RefundRequest;
import com.support.agent.model.entity.Ticket;
import com.support.agent.model.enums.ApprovalActionType;
import com.support.agent.model.enums.OrderStatus;
import com.support.agent.model.enums.RefundStatus;
import com.support.agent.model.enums.TicketStatus;
import com.support.agent.repository.CustomerOrderRepository;
import com.support.agent.repository.RefundRequestRepository;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Refund business rules. The agent can only create a draft; executing the refund requires a human
 * approval through {@link ApprovalService}.
 */
@Service
@RequiredArgsConstructor
public class RefundService {

    private static final Duration RETURN_WINDOW = Duration.ofDays(7);
    private static final DateTimeFormatter REFUND_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final EnumSet<RefundStatus> OPEN_STATUSES = EnumSet.of(
            RefundStatus.PENDING_APPROVAL, RefundStatus.APPROVED, RefundStatus.EXECUTING);

    private final CustomerOrderRepository orderRepository;
    private final RefundRequestRepository refundRepository;
    private final TicketService ticketService;
    private final ApprovalService approvalService;

    @Transactional(readOnly = true, noRollbackFor = BusinessException.class)
    public RefundEligibilityView checkEligibility(String orderNo, String customerNo) {
        CustomerOrder order = orderRepository.findByOrderNo(orderNo)
                .filter(candidate -> candidate.getCustomerNo().equals(customerNo))
                .orElseThrow(() -> BusinessException.notFound("未查询到订单: " + orderNo));
        return evaluate(order);
    }

    @Transactional(noRollbackFor = RefundRejectionException.class)
    public RefundDraftView createDraft(String orderNo, String customerNo, String reason,
                                       UUID ticketId, String conversationId) {
        return createDraft(orderNo, customerNo, reason, ticketId, conversationId, null);
    }

    /**
     * Creates a refund draft and approval request. {@code requestedAmount} may be {@code null}
     * (full remaining refundable amount) or a partial amount; the amount is always validated
     * server-side against the remaining refundable amount of the order and locked into the
     * approval payload.
     */
    @Transactional(noRollbackFor = RefundRejectionException.class)
    public RefundDraftView createDraft(String orderNo, String customerNo, String reason,
                                       UUID ticketId, String conversationId,
                                       BigDecimal requestedAmount) {
        CustomerOrder order = orderRepository.findByOrderNoForUpdate(orderNo)
                .filter(candidate -> candidate.getCustomerNo().equals(customerNo))
                .orElseThrow(() -> RefundRejectionException.notFound("未查询到订单: " + orderNo));

        RefundEligibilityView eligibility = evaluate(order);
        if (!eligibility.eligible()) {
            throw RefundRejectionException.ineligible("该订单暂不支持退款：" + eligibility.reason());
        }
        BigDecimal amount = resolveRefundAmount(requestedAmount, eligibility.maxAmount());

        // Validate the ticket state before inserting anything. Any later failure now rolls back
        // the whole transaction instead of leaving orphan refund/approval rows behind.
        Ticket ticket = ticketService.getById(ticketId);
        if (!ticket.getCustomerNo().equals(customerNo)) {
            throw BusinessException.notFound("工单不存在: " + ticketId);
        }
        ticketService.validateTransition(ticket, TicketStatus.WAITING_APPROVAL);

        RefundRequest existing = refundRepository
                .findFirstByOrderNoAndStatusInOrderByCreatedAtDesc(orderNo, OPEN_STATUSES)
                .orElse(null);
        if (existing != null) {
            ApprovalRequest approval = existing.getApprovalId() == null
                    ? null
                    : approvalService.getById(existing.getApprovalId());
            return new RefundDraftView(
                    existing.getRefundNo(),
                    approval == null ? null : approval.getApprovalNo(),
                    existing.getOrderNo(),
                    existing.getAmount(),
                    existing.getStatus(),
                    "该订单已有退款申请，无需重复提交。");
        }

        RefundRequest refund = new RefundRequest();
        refund.setRefundNo(nextRefundNo());
        refund.setTicketId(ticketId);
        refund.setOrderNo(orderNo);
        refund.setCustomerNo(customerNo);
        refund.setAmount(amount);
        refund.setReason(reason);
        refund.setStatus(RefundStatus.PENDING_APPROVAL);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("refundNo", refund.getRefundNo());
        payload.put("orderNo", orderNo);
        payload.put("customerNo", customerNo);
        payload.put("amount", amount);
        payload.put("currency", order.getCurrency());
        payload.put("reason", reason);
        payload.put("eligibility", eligibility.reason());

        ApprovalRequest approval = approvalService.request(
                ApprovalActionType.REFUND,
                ticketId,
                conversationId,
                "退款审批：" + orderNo + " / ¥" + amount,
                payload,
                "refund-agent");

        refund.setApprovalId(approval.getId());
        refund = refundRepository.save(refund);

        ticketService.transition(ticket, TicketStatus.WAITING_APPROVAL);

        return new RefundDraftView(
                refund.getRefundNo(),
                approval.getApprovalNo(),
                refund.getOrderNo(),
                refund.getAmount(),
                refund.getStatus(),
                "退款草稿已生成，等待人工审批后执行。");
    }

    private BigDecimal resolveRefundAmount(BigDecimal requestedAmount, BigDecimal maxAmount) {
        BigDecimal max = maxAmount == null ? BigDecimal.ZERO : maxAmount;
        BigDecimal amount = requestedAmount == null ? max : requestedAmount;
        if (amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw RefundRejectionException.ineligible("退款金额必须大于 0");
        }
        if (amount.compareTo(max) > 0) {
            throw RefundRejectionException.ineligible(
                    "退款金额超过可退上限，最多可退 " + max.setScale(2, RoundingMode.HALF_UP) + " 元");
        }
        if (amount.stripTrailingZeros().scale() > 2) {
            throw RefundRejectionException.ineligible("退款金额最多保留两位小数");
        }
        return amount.setScale(2, RoundingMode.HALF_UP);
    }

    @Transactional(readOnly = true)
    public RefundRequest getByNo(String refundNo) {
        return refundRepository.findByRefundNo(refundNo)
                .orElseThrow(() -> BusinessException.notFound("退款申请不存在: " + refundNo));
    }

    private RefundEligibilityView evaluate(CustomerOrder order) {
        BigDecimal executed = refundRepository
                .sumAmountByOrderNoAndStatus(order.getOrderNo(), RefundStatus.EXECUTED);
        BigDecimal remaining = order.getTotalAmount()
                .subtract(executed == null ? BigDecimal.ZERO : executed)
                .max(BigDecimal.ZERO);
        return switch (order.getStatus()) {
            case CANCELLED -> ineligible("订单已取消，无需退款");
            case REFUNDING -> ineligible("该订单正在退款处理中");
            case REFUNDED -> ineligible("该订单已完成退款");
            case DELIVERED -> evaluateDelivered(order, remaining);
            case PARTIALLY_REFUNDED -> evaluateRemaining(remaining, "订单已部分退款，可申请剩余金额退款");
            case PAID, SHIPPED -> evaluateRemaining(remaining, "订单尚未完成，可申请取消/退款");
        };
    }

    private RefundEligibilityView evaluateDelivered(CustomerOrder order, BigDecimal remaining) {
        if (remaining.compareTo(BigDecimal.ZERO) <= 0) {
            return ineligible("该订单已完成退款");
        }
        Instant deliveredAt = order.getDeliveredAt();
        if (deliveredAt == null) {
            // Missing delivery timestamp is a data anomaly: fail closed and route to a human
            // instead of granting a refund by default.
            return ineligible("订单签收信息异常，暂不支持自助退款，请联系人工客服核实");
        }
        if (deliveredAt.isBefore(Instant.now().minus(RETURN_WINDOW))) {
            return ineligible("已超过签收后 7 天无理由退货期限");
        }
        return new RefundEligibilityView(true, "已签收且在 7 天无理由退货期内", remaining);
    }

    private RefundEligibilityView evaluateRemaining(BigDecimal remaining, String reason) {
        if (remaining.compareTo(BigDecimal.ZERO) <= 0) {
            return ineligible("该订单已完成退款");
        }
        return new RefundEligibilityView(true, reason, remaining);
    }

    private RefundEligibilityView ineligible(String reason) {
        return new RefundEligibilityView(false, reason, BigDecimal.ZERO);
    }

    private String nextRefundNo() {
        for (int attempt = 0; attempt < 10; attempt++) {
            String candidate = "R" + LocalDate.now().format(REFUND_DATE) + "-"
                    + Integer.toString(ThreadLocalRandom.current().nextInt(100000, 1000000));
            if (!refundRepository.existsByRefundNo(candidate)) {
                return candidate;
            }
        }
        throw BusinessException.invalidState("无法生成唯一退款单号，请重试");
    }
}
