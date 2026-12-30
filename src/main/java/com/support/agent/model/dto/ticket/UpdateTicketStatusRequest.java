package com.support.agent.model.dto.ticket;

import com.support.agent.model.enums.TicketStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

@Schema(description = "更新工单状态请求")
public record UpdateTicketStatusRequest(
        @Schema(description = "目标工单状态", example = "RESOLVED")
        @NotNull(message = "status 不能为空") TicketStatus status,

        @Schema(description = "处理结论", example = "已为客户完成退款审批")
        @Size(max = 2000) String resolution,

        @Schema(description = "负责人账号", example = "staff-agent")
        @Size(max = 64) String assignee) {
}
