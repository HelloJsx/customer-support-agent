package com.support.agent.controller;

import com.support.agent.common.api.ApiResponse;
import com.support.agent.model.dto.order.LogisticsView;
import com.support.agent.model.dto.order.OrderView;
import com.support.agent.security.ClientAccessGuard;
import com.support.agent.service.OrderService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "Orders", description = "订单与物流查询（演示业务数据）")
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class OrderController {

    private final OrderService orderService;
    private final ClientAccessGuard accessGuard;

    @Operation(summary = "查询订单详情",
            description = "权限：CUSTOMER / AGENT / ADMIN / SERVICE。CUSTOMER 的 customerNo 仅从 token 解析，"
                    + "跨客户访问与订单不存在均返回 40400；员工/服务调用需传 customerNo。"
                    + "种子订单：ORD-2026001..ORD-2026005（CUST-001）、ORD-2026010（CUST-002）。")
    @GetMapping("/orders/{orderNo}")
    public ApiResponse<OrderView> getOrder(
            @Parameter(description = "订单号", example = "ORD-2026001") @PathVariable String orderNo,
            @Parameter(description = "客户号（仅员工/服务调用需要；CUSTOMER 传值会被忽略）", example = "CUST-001")
            @RequestParam(required = false) String customerNo) {
        String effectiveCustomerNo = accessGuard.resolveCustomerNo(customerNo);
        return ApiResponse.ok(orderService.getOrderView(orderNo, effectiveCustomerNo));
    }

    @Operation(summary = "查询订单物流",
            description = "权限：CUSTOMER / AGENT / ADMIN / SERVICE。客户范围校验规则同订单详情，"
                    + "跨客户访问与订单不存在均返回 40400。")
    @GetMapping("/orders/{orderNo}/logistics")
    public ApiResponse<LogisticsView> getLogistics(
            @Parameter(description = "订单号", example = "ORD-2026002") @PathVariable String orderNo,
            @Parameter(description = "客户号（仅员工/服务调用需要；CUSTOMER 传值会被忽略）", example = "CUST-001")
            @RequestParam(required = false) String customerNo) {
        String effectiveCustomerNo = accessGuard.resolveCustomerNo(customerNo);
        return ApiResponse.ok(orderService.getLogistics(orderNo, effectiveCustomerNo));
    }

    @Operation(summary = "查询客户订单列表",
            description = "权限：CUSTOMER / AGENT / ADMIN / SERVICE。CUSTOMER 只能查询自身 customerNo，"
                    + "跨客户访问返回 40300。")
    @GetMapping("/customers/{customerNo}/orders")
    public ApiResponse<List<OrderView>> customerOrders(
            @Parameter(description = "客户号", example = "CUST-001") @PathVariable String customerNo) {
        accessGuard.requireCustomerAccess(customerNo);
        return ApiResponse.ok(orderService.ordersOf(customerNo));
    }
}
