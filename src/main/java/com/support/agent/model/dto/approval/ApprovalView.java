package com.support.agent.model.dto.approval;

import com.support.agent.model.entity.ApprovalRequest;
import com.support.agent.model.enums.ApprovalActionType;
import com.support.agent.model.enums.ApprovalStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.UUID;

@Schema(description = "审批单信息")
public record ApprovalView(
        @Schema(description = "审批单主键 ID") UUID id,
        @Schema(description = "审批单号", example = "AP20261224-654321") String approvalNo,
        @Schema(description = "关联工单 ID") UUID ticketId,
        @Schema(description = "关联会话 ID") String conversationId,
        @Schema(description = "审批动作类型") ApprovalActionType actionType,
        @Schema(description = "审批摘要", example = "订单 ORD-2026001 退款 399.00 元") String summary,
        @Schema(description = "审批载荷（JSON 字符串，包含金额、订单号、退款单号等锁定信息）") String payload,
        @Schema(description = "审批状态") ApprovalStatus status,
        @Schema(description = "发起人", example = "REFUND") String requestedBy,
        @Schema(description = "发起时间（ISO-8601 UTC）") Instant requestedAt,
        @Schema(description = "决策人", example = "staff-admin") String decidedBy,
        @Schema(description = "决策时间（ISO-8601 UTC）") Instant decidedAt,
        @Schema(description = "审批备注") String comment) {

    public static ApprovalView from(ApprovalRequest request) {
        return new ApprovalView(
                request.getId(),
                request.getApprovalNo(),
                request.getTicketId(),
                request.getConversationId(),
                request.getActionType(),
                request.getSummary(),
                request.getPayload(),
                request.getStatus(),
                request.getRequestedBy(),
                request.getCreatedAt(),
                request.getDecidedBy(),
                request.getDecidedAt(),
                request.getComment());
    }
}
