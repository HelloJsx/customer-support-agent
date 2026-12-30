package com.support.agent.model.dto.usage;

import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;

@Schema(description = "分组用量统计")
public record UsageGroup(
        @Schema(description = "分组键（Agent 名或模型名）", example = "KNOWLEDGE") String key,
        @Schema(description = "调用次数", example = "12") long calls,
        @Schema(description = "输入 Token 数", example = "3200") long inputTokens,
        @Schema(description = "输出 Token 数", example = "1500") long outputTokens,
        @Schema(description = "总 Token 数", example = "4700") long totalTokens,
        @Schema(description = "估算成本（单位：元）", example = "0.0123") BigDecimal estimatedCost) {
}
