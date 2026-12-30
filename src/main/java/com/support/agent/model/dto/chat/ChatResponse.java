package com.support.agent.model.dto.chat;

import com.support.agent.model.enums.Intent;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

@Schema(description = "对话响应")
public record ChatResponse(
        @Schema(description = "会话 ID") String conversationId,
        @Schema(description = "当前工单号", example = "T20261224-123456") String ticketNo,
        @Schema(description = "路由意图") Intent intent,
        @Schema(description = "路由置信度，0~1", example = "0.92") double confidence,
        @Schema(description = "路由原因；人工接管时为 human_takeover", example = "keyword:refund") String routingReason,
        @Schema(description = "最终回复内容") String answer,
        @Schema(description = "知识引用列表，无引用时为空数组") List<Citation> citations,
        @Schema(description = "是否产生待审批动作") boolean requiresApproval,
        @Schema(description = "审批单号，无则省略", example = "AP20261224-654321") String approvalNo,
        @Schema(description = "退款单号，无则省略", example = "R20261224-111111") String refundNo,
        @Schema(description = "已调用工具列表，格式 toolName(...)") List<String> toolsUsed,
        @Schema(description = "本次对话执行轨迹") List<AgentStepView> trace,
        @Schema(description = "会话是否已由人工接管") boolean handledByHuman) {
}
