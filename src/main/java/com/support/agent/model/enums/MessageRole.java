package com.support.agent.model.enums;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "消息角色")
public enum MessageRole {
    @Schema(description = "用户") USER,
    @Schema(description = "AI 助手") ASSISTANT,
    @Schema(description = "人工客服") HUMAN_AGENT,
    @Schema(description = "系统消息") SYSTEM
}
