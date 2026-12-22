package com.support.agent.service;

import com.support.agent.common.exception.BusinessException;
import com.support.agent.model.entity.ApprovalRequest;
import com.support.agent.model.entity.RefundRequest;
import com.support.agent.model.enums.ApprovalActionType;
import com.support.agent.model.enums.RefundStatus;
import com.support.agent.repository.RefundRequestRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class RefundApprovalHandler implements ApprovalActionHandler {

    private final RefundRequestRepository refundRepository;
    private final OrderService orderService;

    @Override
    public ApprovalActionType actionType() {
        return ApprovalActionType.REFUND;
    }

    @Override
    public void apply(ApprovalRequest request, boolean approved) {
        RefundRequest refund = refundRepository.findByApprovalId(request.getId())
                .orElseThrow(() -> BusinessException.notFound("退款申请不存在"));
        refund.setStatus(approved ? RefundStatus.APPROVED : RefundStatus.REJECTED);
        refundRepository.save(refund);
        if (approved) {
            orderService.markRefunding(refund.getOrderNo());
        }
    }
}
