package com.support.agent.model.dto.ticket;

import com.support.agent.model.enums.Intent;
import com.support.agent.model.enums.TicketPriority;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

@Schema(description = "创建工单请求")
public record CreateTicketRequest(
        @Schema(description = "客户号", example = "CUST-001")
        @NotBlank(message = "customerNo 不能为空")
        @Size(max = 64) String customerNo,

        @Schema(description = "关联会话 ID，可选", example = "2f1c8b0e-1a2b-4c3d-9e8f-0123456789ab")
        @Size(max = 64) String conversationId,

        @Schema(description = "工单主题", example = "订单退款进度咨询")
        @NotBlank(message = "subject 不能为空")
        @Size(max = 255) String subject,

        @Schema(description = "问题描述", example = "客户反馈订单 ORD-2026001 已送达但退款尚未到账")
        @Size(max = 4000) String description,

        @Schema(description = "意图分类，可选，未传时默认为 UNKNOWN") Intent intent,

        @Schema(description = "优先级，可选，未传时默认为 NORMAL") TicketPriority priority) {
}
