package com.support.agent.model.dto.chat;

import com.support.agent.model.enums.MessageRole;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Schema(description = "会话消息")
public record MessageView(
        @Schema(description = "消息 ID") UUID id,
        @Schema(description = "消息角色") MessageRole role,
        @Schema(description = "消息内容") String content,
        @Schema(description = "处理该消息的 Agent 或操作人", example = "KNOWLEDGE") String agentName,
        @Schema(description = "知识引用列表，无引用时为 []") List<Citation> citations,
        @Schema(description = "创建时间（ISO-8601 UTC）") Instant createdAt) {
}
