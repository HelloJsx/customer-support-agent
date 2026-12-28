package com.support.agent.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.common.exception.BusinessException;
import com.support.agent.model.entity.ApprovalRequest;
import com.support.agent.model.entity.RefundRequest;
import com.support.agent.model.enums.ApprovalActionType;
import com.support.agent.model.enums.RefundStatus;
import com.support.agent.repository.RefundRequestRepository;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class RefundApprovalHandler implements ApprovalActionHandler {

    private final RefundRequestRepository refundRepository;
    private final OrderService orderService;
    private final OutboxService outboxService;
    private final ObjectMapper objectMapper;

    @Override
    public ApprovalActionType actionType() {
        return ApprovalActionType.REFUND;
    }

    @Override
    public void apply(ApprovalRequest request, boolean approved) {
        RefundRequest refund = refundRepository.findByApprovalId(request.getId())
                .orElseThrow(() -> BusinessException.notFound("退款申请不存在"));
        if (!approved) {
            refund.setStatus(RefundStatus.REJECTED);
            refundRepository.save(refund);
            return;
        }
        verifyLockedPayload(request, refund);
        refund.setStatus(RefundStatus.APPROVED);
        refund.setFailureReason(null);
        refundRepository.save(refund);
        orderService.markRefunding(refund.getOrderNo());

        // Approval only queues execution. The actual refund is performed asynchronously by the
        // outbox processor through the configured RefundGateway. The locked amount is carried in
        // the payload and must match the persisted refund amount.
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("refundNo", refund.getRefundNo());
        payload.put("orderNo", refund.getOrderNo());
        payload.put("customerNo", refund.getCustomerNo());
        payload.put("amount", refund.getAmount());
        payload.put("approvalNo", request.getApprovalNo());
        outboxService.enqueueOnce(OutboxService.REFUND_EXECUTION_REQUESTED, refund.getRefundNo(), payload);
    }

    /**
     * Fails closed when the amount locked in the approval payload does not match the persisted
     * refund request, so a tampered or stale approval can never execute a different amount.
     */
    private void verifyLockedPayload(ApprovalRequest request, RefundRequest refund) {
        JsonNode payload;
        try {
            payload = objectMapper.readTree(request.getPayload() == null ? "{}" : request.getPayload());
        } catch (JsonProcessingException ex) {
            throw BusinessException.invalidState("审批单内容不合法，拒绝执行退款: " + request.getApprovalNo());
        }
        if (payload == null || !payload.hasNonNull("amount")) {
            throw BusinessException.invalidState("审批单缺少锁定金额，拒绝执行退款: " + request.getApprovalNo());
        }
        BigDecimal lockedAmount;
        try {
            lockedAmount = payload.get("amount").decimalValue();
        } catch (RuntimeException ex) {
            throw BusinessException.invalidState("审批单锁定金额不合法，拒绝执行退款: " + request.getApprovalNo());
        }
        if (lockedAmount == null || lockedAmount.compareTo(refund.getAmount()) != 0) {
            throw BusinessException.invalidState("审批单锁定金额与退款申请不一致，拒绝执行退款: "
                    + request.getApprovalNo());
        }
        if (payload.hasNonNull("orderNo")
                && !refund.getOrderNo().equals(payload.get("orderNo").asText())) {
            throw BusinessException.invalidState("审批单锁定订单与退款申请不一致，拒绝执行退款: "
                    + request.getApprovalNo());
        }
        if (payload.hasNonNull("refundNo")
                && !refund.getRefundNo().equals(payload.get("refundNo").asText())) {
            throw BusinessException.invalidState("审批单锁定退款单与退款申请不一致，拒绝执行退款: "
                    + request.getApprovalNo());
        }
    }
}
