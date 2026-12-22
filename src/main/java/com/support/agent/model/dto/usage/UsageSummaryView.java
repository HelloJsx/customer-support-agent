package com.support.agent.model.dto.usage;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

public record UsageSummaryView(
        Instant from,
        Instant to,
        long calls,
        long inputTokens,
        long outputTokens,
        long totalTokens,
        BigDecimal estimatedCost,
        List<UsageGroup> byAgent,
        List<UsageGroup> byModel) {
}
