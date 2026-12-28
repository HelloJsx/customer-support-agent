package com.support.agent.service;

import com.support.agent.common.exception.BusinessException;
import com.support.agent.common.observability.TraceSpans;
import com.support.agent.config.LogisticsProperties;
import com.support.agent.logistics.LocalLogisticsProvider;
import com.support.agent.logistics.LogisticsProvider;
import com.support.agent.logistics.LogisticsQuery;
import com.support.agent.logistics.LogisticsResult;
import com.support.agent.model.dto.order.LogisticsView;
import com.support.agent.model.dto.order.OrderView;
import com.support.agent.model.entity.CustomerOrder;
import com.support.agent.model.enums.OrderStatus;
import com.support.agent.repository.CustomerOrderRepository;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
public class OrderService {

    private final CustomerOrderRepository orderRepository;
    private final LogisticsProvider logisticsProvider;
    private final LogisticsProperties logisticsProperties;
    private final TraceSpans traceSpans;

    @Transactional(readOnly = true, noRollbackFor = BusinessException.class)
    public OrderView getOrderView(String orderNo, String customerNo) {
        return toView(requireOwnedOrder(orderNo, customerNo));
    }

    @Transactional(readOnly = true, noRollbackFor = BusinessException.class)
    public LogisticsView getLogistics(String orderNo, String customerNo) {
        CustomerOrder order = requireOwnedOrder(orderNo, customerNo);
        LogisticsQuery query = new LogisticsQuery(
                order.getOrderNo(),
                order.getCustomerNo(),
                order.getCarrier(),
                order.getTrackingNo(),
                order.getStatus().name());
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("logistics.provider", logisticsProperties.getProvider());
        tags.put("logistics.order_no", order.getOrderNo());
        tags.put("logistics.order_status", order.getStatus().name());
        LogisticsResult result;
        try {
            result = traceSpans.observe("logistics.query", tags, () -> {
                try {
                    LogisticsResult resolved = logisticsProvider.query(query);
                    traceSpans.tagCurrent("logistics.status", "ok");
                    return resolved;
                } catch (RuntimeException ex) {
                    traceSpans.tagCurrent("logistics.status", "error");
                    throw ex;
                }
            });
        } catch (RuntimeException ex) {
            // External carrier failures must degrade to the deterministic local view instead of
            // breaking order queries; details stay in logs only.
            log.warn("Logistics provider '{}' failed for order {}, falling back to local status: {}",
                    logisticsProperties.getProvider(), order.getOrderNo(), ex.getMessage());
            result = null;
        }
        if (result == null) {
            result = new LogisticsResult(
                    order.getCarrier(),
                    order.getTrackingNo(),
                    order.getStatus().name(),
                    LocalLogisticsProvider.latestEvent(order.getStatus().name()));
        }
        return new LogisticsView(
                order.getOrderNo(),
                result.carrier(),
                result.trackingNo(),
                result.status(),
                result.latestEvent());
    }

    @Transactional(readOnly = true)
    public List<OrderView> ordersOf(String customerNo) {
        return orderRepository.findByCustomerNoOrderByCreatedAtDesc(customerNo).stream()
                .map(this::toView)
                .toList();
    }

    @Transactional
    public void markRefunding(String orderNo) {
        orderRepository.findByOrderNo(orderNo).ifPresent(order -> {
            order.setStatus(OrderStatus.REFUNDING);
            orderRepository.save(order);
        });
    }

    @Transactional(readOnly = true)
    public CustomerOrder requireOwnedOrder(String orderNo, String customerNo) {
        CustomerOrder order = orderRepository.findByOrderNo(orderNo)
                .orElseThrow(() -> BusinessException.notFound("未查询到订单: " + orderNo));
        // Do not reveal that another customer's order exists.
        if (!order.getCustomerNo().equals(customerNo)) {
            throw BusinessException.notFound("未查询到订单: " + orderNo);
        }
        return order;
    }

    private OrderView toView(CustomerOrder order) {
        return new OrderView(
                order.getOrderNo(),
                order.getCustomerNo(),
                order.getStatus(),
                order.getTotalAmount(),
                order.getCurrency(),
                order.getItemSummary(),
                order.getTrackingNo(),
                order.getCarrier(),
                order.getPaidAt(),
                order.getDeliveredAt());
    }
}
