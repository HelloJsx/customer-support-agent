package com.support.agent.model.enums;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "工单状态")
public enum TicketStatus {
    @Schema(description = "待处理") PENDING,
    @Schema(description = "处理中") IN_PROGRESS,
    @Schema(description = "等待审批") WAITING_APPROVAL,
    @Schema(description = "已解决") RESOLVED,
    @Schema(description = "已升级") ESCALATED,
    @Schema(description = "已关闭") CLOSED
}
