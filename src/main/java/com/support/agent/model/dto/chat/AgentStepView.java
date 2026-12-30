package com.support.agent.model.dto.chat;

import com.support.agent.model.entity.AgentTrace;
import com.support.agent.model.enums.AgentType;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;

@Schema(description = "Agent 执行步骤")
public record AgentStepView(
        @Schema(description = "步骤序号", example = "1") int stepNo,
        @Schema(description = "所属对话轮次", example = "1") int turnNo,
        @Schema(description = "执行 Agent") AgentType agent,
        @Schema(description = "执行动作", example = "classify_intent") String action,
        @Schema(description = "输入摘要") String inputSummary,
        @Schema(description = "输出摘要") String outputSummary,
        @Schema(description = "决策结果", example = "REFUND") String decision,
        @Schema(description = "耗时（毫秒）", example = "12") long latencyMs,
        @Schema(description = "记录时间（ISO-8601 UTC）") Instant createdAt) {

    public static AgentStepView from(AgentTrace trace) {
        return new AgentStepView(
                trace.getStepNo(),
                trace.getTurnNo(),
                trace.getAgent(),
                trace.getAction(),
                trace.getInputSummary(),
                trace.getOutputSummary(),
                trace.getDecision(),
                trace.getLatencyMs() == null ? 0L : trace.getLatencyMs(),
                trace.getCreatedAt());
    }
}
