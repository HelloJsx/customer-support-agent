package com.support.agent.model.enums;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "审批状态")
public enum ApprovalStatus {
    @Schema(description = "待审批") PENDING,
    @Schema(description = "已通过") APPROVED,
    @Schema(description = "已驳回") REJECTED,
    @Schema(description = "已取消") CANCELLED
}
