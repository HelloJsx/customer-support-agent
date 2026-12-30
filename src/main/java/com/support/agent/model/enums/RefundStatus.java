package com.support.agent.model.enums;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "退款状态")
public enum RefundStatus {
    @Schema(description = "草稿") DRAFT,
    @Schema(description = "待审批") PENDING_APPROVAL,
    @Schema(description = "已通过") APPROVED,
    @Schema(description = "执行中") EXECUTING,
    @Schema(description = "已驳回") REJECTED,
    @Schema(description = "已执行") EXECUTED,
    @Schema(description = "执行失败") FAILED
}
