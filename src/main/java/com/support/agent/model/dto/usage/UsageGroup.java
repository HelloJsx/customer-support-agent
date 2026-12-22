package com.support.agent.model.dto.usage;

import java.math.BigDecimal;

public record UsageGroup(
        String key,
        long calls,
        long inputTokens,
        long outputTokens,
        long totalTokens,
        BigDecimal estimatedCost) {
}
