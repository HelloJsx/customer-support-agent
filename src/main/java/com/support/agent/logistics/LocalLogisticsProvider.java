package com.support.agent.logistics;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Deterministic local logistics provider used by the default profile and tests. It derives the
 * latest tracking event from the order status without calling any external carrier system.
 */
@Component
@ConditionalOnProperty(prefix = "app.logistics", name = "provider",
        havingValue = "local", matchIfMissing = true)
public class LocalLogisticsProvider implements LogisticsProvider {

    @Override
    public LogisticsResult query(LogisticsQuery query) {
        return new LogisticsResult(
                query.carrier(),
                query.trackingNo(),
                query.orderStatus(),
                latestEvent(query.orderStatus()));
    }

    public static String latestEvent(String orderStatus) {
        if (orderStatus == null) {
            return "暂无物流信息";
        }
        return switch (orderStatus) {
            case "PAID" -> "商家已接单，正在备货";
            case "SHIPPED" -> "包裹已揽收，运输中";
            case "DELIVERED" -> "包裹已签收";
            case "CANCELLED" -> "订单已取消";
            case "PARTIALLY_REFUNDED" -> "部分退款处理完成";
            case "REFUNDING" -> "退款处理中";
            case "REFUNDED" -> "退款已完成";
            default -> "暂无物流信息";
        };
    }
}
