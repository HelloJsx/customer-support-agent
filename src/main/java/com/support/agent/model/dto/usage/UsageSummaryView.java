package com.support.agent.model.dto.usage;

import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

@Schema(description = "Token 用量汇总")
public record UsageSummaryView(
        @Schema(description = "统计起始时间（ISO-8601 UTC）") Instant from,
        @Schema(description = "统计结束时间（ISO-8601 UTC）") Instant to,
        @Schema(description = "总调用次数", example = "42") long calls,
        @Schema(description = "总输入 Token 数", example = "12000") long inputTokens,
        @Schema(description = "总输出 Token 数", example = "5000") long outputTokens,
        @Schema(description = "总 Token 数", example = "17000") long totalTokens,
        @Schema(description = "估算总成本（单位：元）", example = "0.0456") BigDecimal estimatedCost,
        @Schema(description = "按 Agent 分组的用量") List<UsageGroup> byAgent,
        @Schema(description = "按模型分组的用量") List<UsageGroup> byModel) {
}
