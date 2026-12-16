package com.support.agent.tool;

import com.support.agent.model.dto.order.LogisticsView;
import com.support.agent.model.dto.order.OrderView;
import com.support.agent.service.OrderService;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Order tools. {@link #bindTo(String)} returns a per-request tool object with the authenticated
 * {@code customerNo} captured server-side, so the LLM can never supply or forge another customer's
 * identifier.
 */
@Component
@RequiredArgsConstructor
public class OrderTool {

    private final OrderService orderService;

    public BoundOrderTool bindTo(String customerNo) {
        return new BoundOrderTool(orderService, customerNo);
    }

    @RequiredArgsConstructor
    public static class BoundOrderTool {

        private final OrderService orderService;
        private final String customerNo;

        @Tool(name = "queryOrder", value = "根据订单号查询订单状态、商品、金额。订单号形如 ORD-2026001。")
        public OrderView queryOrder(@P("订单号，例如 ORD-2026001") String orderNo) {
            return orderService.getOrderView(orderNo, customerNo);
        }

        @Tool(name = "queryLogistics", value = "根据订单号查询承运商、运单号和最新物流进度。")
        public LogisticsView queryLogistics(@P("订单号，例如 ORD-2026001") String orderNo) {
            return orderService.getLogistics(orderNo, customerNo);
        }

        @Tool(name = "listCustomerOrders", value = "列出当前客户最近的订单。")
        public List<OrderView> listCustomerOrders() {
            return orderService.ordersOf(customerNo);
        }
    }
}
