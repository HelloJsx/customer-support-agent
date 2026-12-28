package com.support.agent.logistics;

public record LogisticsResult(
        String carrier,
        String trackingNo,
        String status,
        String latestEvent) {
}
