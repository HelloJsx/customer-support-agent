package com.support.agent.model.dto.ticket;

import com.support.agent.model.entity.Ticket;
import com.support.agent.model.enums.Intent;
import com.support.agent.model.enums.TicketPriority;
import com.support.agent.model.enums.TicketStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.UUID;

@Schema(description = "工单信息")
public record TicketResponse(
        @Schema(description = "工单主键 ID") UUID id,
        @Schema(description = "工单号", example = "T20261224-123456") String ticketNo,
        @Schema(description = "关联会话 ID") String conversationId,
        @Schema(description = "客户号", example = "CUST-001") String customerNo,
        @Schema(description = "工单主题", example = "订单退款进度咨询") String subject,
        @Schema(description = "意图分类") Intent intent,
        @Schema(description = "工单状态") TicketStatus status,
        @Schema(description = "优先级") TicketPriority priority,
        @Schema(description = "负责人账号", example = "staff-agent") String assignee,
        @Schema(description = "处理结论") String resolution,
        @Schema(description = "是否已由人工接管") boolean humanHandled,
        @Schema(description = "接管人账号", example = "staff-agent") String handledBy,
        @Schema(description = "创建时间（ISO-8601 UTC）") Instant createdAt,
        @Schema(description = "更新时间（ISO-8601 UTC）") Instant updatedAt,
        @Schema(description = "关闭时间（ISO-8601 UTC）") Instant closedAt) {

    public static TicketResponse from(Ticket ticket) {
        return new TicketResponse(
                ticket.getId(),
                ticket.getTicketNo(),
                ticket.getConversationId(),
                ticket.getCustomerNo(),
                ticket.getSubject(),
                ticket.getIntent(),
                ticket.getStatus(),
                ticket.getPriority(),
                ticket.getAssignee(),
                ticket.getResolution(),
                ticket.isHumanHandled(),
                ticket.getHandledBy(),
                ticket.getCreatedAt(),
                ticket.getUpdatedAt(),
                ticket.getClosedAt());
    }
}
