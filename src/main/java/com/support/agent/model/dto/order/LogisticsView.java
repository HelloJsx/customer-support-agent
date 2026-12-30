package com.support.agent.model.dto.order;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "订单物流信息")
public record LogisticsView(
        @Schema(description = "订单号", example = "ORD-2026002") String orderNo,
        @Schema(description = "物流承运商", example = "圆通速递") String carrier,
        @Schema(description = "物流单号", example = "YT9988776655") String trackingNo,
        @Schema(description = "物流状态", example = "运输中") String status,
        @Schema(description = "最新物流事件", example = "包裹已到达上海转运中心") String latestEvent) {
}
