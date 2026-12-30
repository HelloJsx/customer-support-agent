package com.support.agent.model.dto.refund;

import com.support.agent.model.enums.RefundStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;

@Schema(description = "退款草稿信息")
public record RefundDraftView(
        @Schema(description = "退款单号", example = "R20261224-111111") String refundNo,
        @Schema(description = "关联审批单号", example = "AP20261224-654321") String approvalNo,
        @Schema(description = "订单号", example = "ORD-2026001") String orderNo,
        @Schema(description = "退款金额", example = "399.00") BigDecimal amount,
        @Schema(description = "退款状态") RefundStatus status,
        @Schema(description = "提示信息") String message) {
}
