package com.support.agent.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.support.agent.common.observability.TraceSpans;
import com.support.agent.config.LogisticsProperties;
import com.support.agent.logistics.LocalLogisticsProvider;
import com.support.agent.logistics.LogisticsProvider;
import com.support.agent.model.dto.order.LogisticsView;
import com.support.agent.model.entity.CustomerOrder;
import com.support.agent.model.enums.OrderStatus;
import com.support.agent.repository.CustomerOrderRepository;
import io.micrometer.tracing.test.simple.SimpleTracer;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class LogisticsProviderTest {

    @Test
    void localProviderMapsOrderStatusToEventAndSupportsPartialRefund() {
        LocalLogisticsProvider provider = new LocalLogisticsProvider();

        assertThat(LocalLogisticsProvider.latestEvent("SHIPPED")).isEqualTo("包裹已揽收，运输中");
        assertThat(LocalLogisticsProvider.latestEvent("DELIVERED")).isEqualTo("包裹已签收");
        assertThat(LocalLogisticsProvider.latestEvent("PARTIALLY_REFUNDED")).isEqualTo("部分退款处理完成");
        assertThat(LocalLogisticsProvider.latestEvent("REFUNDED")).isEqualTo("退款已完成");
        assertThat(provider.query(new com.support.agent.logistics.LogisticsQuery(
                "ORD-1", "CUST-001", "顺丰", "SF1", "SHIPPED")).latestEvent())
                .isEqualTo("包裹已揽收，运输中");
    }

    @Test
    void customProviderResultIsMappedAndTraced() {
        CustomerOrderRepository repository = mock(CustomerOrderRepository.class);
        when(repository.findByOrderNo("ORD-2026001")).thenReturn(Optional.of(order(OrderStatus.SHIPPED)));
        SimpleTracer tracer = new SimpleTracer();
        TraceSpans traceSpans = new TraceSpans(tracer);
        LogisticsProvider custom = query -> new com.support.agent.logistics.LogisticsResult(
                query.carrier(), query.trackingNo(), "IN_TRANSIT", "已到达分拣中心");
        OrderService service = new OrderService(repository, custom, new LogisticsProperties(), traceSpans);

        LogisticsView view = service.getLogistics("ORD-2026001", "CUST-001");

        assertThat(view.latestEvent()).isEqualTo("已到达分拣中心");
        assertThat(view.trackingNo()).isEqualTo("SF123");
        assertThat(tracer.getSpans()).anySatisfy(span -> {
            assertThat(span.getName()).isEqualTo("logistics.query");
            assertThat(span.getTags())
                    .containsEntry("logistics.provider", "local")
                    .containsEntry("logistics.status", "ok");
        });
    }

    @Test
    void providerFailureDegradesToLocalStatus() {
        CustomerOrderRepository repository = mock(CustomerOrderRepository.class);
        when(repository.findByOrderNo("ORD-2026001")).thenReturn(Optional.of(order(OrderStatus.DELIVERED)));
        LogisticsProvider failing = query -> {
            throw new IllegalStateException("carrier timeout");
        };
        OrderService service = new OrderService(repository, failing, new LogisticsProperties(),
                TraceSpans.noop());

        LogisticsView view = service.getLogistics("ORD-2026001", "CUST-001");

        assertThat(view.latestEvent()).isEqualTo("包裹已签收");
        assertThat(view.status()).isEqualTo("DELIVERED");
        assertThat(view.carrier()).isEqualTo("顺丰速运");
    }

    private CustomerOrder order(OrderStatus status) {
        CustomerOrder order = new CustomerOrder();
        order.setOrderNo("ORD-2026001");
        order.setCustomerNo("CUST-001");
        order.setStatus(status);
        order.setCarrier("顺丰速运");
        order.setTrackingNo("SF123");
        return order;
    }
}
