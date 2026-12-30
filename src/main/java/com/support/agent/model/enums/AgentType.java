package com.support.agent.model.enums;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Agent 类型")
public enum AgentType {
    @Schema(description = "调度/意图路由") SUPERVISOR,
    @Schema(description = "知识问答") KNOWLEDGE,
    @Schema(description = "订单处理") ORDER,
    @Schema(description = "退款处理") REFUND,
    @Schema(description = "回复复核") REVIEWER,
    @Schema(description = "转人工升级") ESCALATION,
    @Schema(description = "未知意图") UNKNOWN,
    @Schema(description = "人工处理") HUMAN
}
