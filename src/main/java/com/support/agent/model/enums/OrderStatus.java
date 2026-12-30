package com.support.agent.model.enums;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "订单状态")
public enum OrderStatus {
    @Schema(description = "已支付") PAID,
    @Schema(description = "已发货") SHIPPED,
    @Schema(description = "已签收") DELIVERED,
    @Schema(description = "已取消") CANCELLED,
    @Schema(description = "退款中") REFUNDING,
    @Schema(description = "部分退款") PARTIALLY_REFUNDED,
    @Schema(description = "已全额退款") REFUNDED
}
