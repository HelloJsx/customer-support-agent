package com.support.agent.model.dto.order;

import com.support.agent.model.enums.OrderStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.Instant;

@Schema(description = "订单信息")
public record OrderView(
        @Schema(description = "订单号", example = "ORD-2026001") String orderNo,
        @Schema(description = "客户号", example = "CUST-001") String customerNo,
        @Schema(description = "订单状态") OrderStatus status,
        @Schema(description = "订单总金额", example = "399.00") BigDecimal totalAmount,
        @Schema(description = "币种", example = "CNY") String currency,
        @Schema(description = "商品摘要", example = "Nimbus 智能音箱 x1") String itemSummary,
        @Schema(description = "物流单号", example = "SF1234567890") String trackingNo,
        @Schema(description = "物流承运商", example = "顺丰速运") String carrier,
        @Schema(description = "支付时间（ISO-8601 UTC）") Instant paidAt,
        @Schema(description = "签收时间（ISO-8601 UTC）") Instant deliveredAt) {
}
