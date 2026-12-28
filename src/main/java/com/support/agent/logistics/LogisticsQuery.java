package com.support.agent.logistics;

public record LogisticsQuery(
        String orderNo,
        String customerNo,
        String carrier,
        String trackingNo,
        String orderStatus) {
}
