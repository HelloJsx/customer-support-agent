package com.support.agent.model.dto.chat;

import com.support.agent.model.enums.Intent;
import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "流式对话 meta 事件数据")
public record StreamMeta(
        @Schema(description = "会话 ID") String conversationId,
        @Schema(description = "当前工单号", example = "T20261224-123456") String ticketNo,
        @Schema(description = "路由意图") Intent intent,
        @Schema(description = "路由置信度，0~1", example = "0.92") double confidence,
        @Schema(description = "路由原因", example = "keyword:refund") String routingReason) {
}
