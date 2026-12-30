package com.support.agent.model.enums;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "工单优先级")
public enum TicketPriority {
    @Schema(description = "低") LOW,
    @Schema(description = "普通") NORMAL,
    @Schema(description = "高") HIGH,
    @Schema(description = "紧急") URGENT
}
