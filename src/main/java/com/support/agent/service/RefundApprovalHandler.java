package com.support.agent.service;

import com.support.agent.common.exception.BusinessException;
import com.support.agent.model.entity.ApprovalRequest;
import com.support.agent.model.entity.RefundRequest;
import com.support.agent.model.enums.ApprovalActionType;
import com.support.agent.model.enums.RefundStatus;
import com.support.agent.repository.RefundRequestRepository;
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
        refund.setStatus(RefundStatus.APPROVED);
        refund.setFailureReason(null);
        refundRepository.save(refund);
        orderService.markRefunding(refund.getOrderNo());

        // Approval only queues execution. The actual refund is performed asynchronously by the
        // outbox processor through the configured RefundGateway.
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("refundNo", refund.getRefundNo());
        payload.put("orderNo", refund.getOrderNo());
        payload.put("customerNo", refund.getCustomerNo());
        payload.put("amount", refund.getAmount());
        payload.put("approvalNo", request.getApprovalNo());
        outboxService.enqueueOnce(OutboxService.REFUND_EXECUTION_REQUESTED, refund.getRefundNo(), payload);
    }
}
