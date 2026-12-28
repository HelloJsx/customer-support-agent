package com.support.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.support.agent.model.entity.CustomerOrder;
import com.support.agent.model.enums.OrderStatus;
import com.support.agent.repository.CustomerOrderRepository;
import com.support.agent.service.RefundService;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "app.refund.outbox.enabled=false")
@ActiveProfiles("local")
class RefundEligibilityTest {

    @Autowired
    private RefundService refundService;
    @Autowired
    private CustomerOrderRepository orderRepository;

    @Test
    void deliveredOrderWithoutDeliveredAtIsNotEligible() {
        CustomerOrder order = order(OrderStatus.DELIVERED, null);
        assertThat(refundService.checkEligibility(order.getOrderNo(), "CUST-001").eligible()).isFalse();
        assertThat(refundService.checkEligibility(order.getOrderNo(), "CUST-001").reason())
                .contains("签收信息异常");
    }

    @Test
    void deliveredWithinWindowIsEligibleAndTooOldIsNot() {
        CustomerOrder fresh = order(OrderStatus.DELIVERED, Instant.now().minus(Duration.ofDays(2)));
        CustomerOrder stale = order(OrderStatus.DELIVERED, Instant.now().minus(Duration.ofDays(8)));

        assertThat(refundService.checkEligibility(fresh.getOrderNo(), "CUST-001").eligible()).isTrue();
        assertThat(refundService.checkEligibility(stale.getOrderNo(), "CUST-001").eligible()).isFalse();
    }

    @Test
    void onlyPaidShippedDeliveredAreEligibleByWhitelist() {
        assertThat(eligible(OrderStatus.PAID, null)).isTrue();
        assertThat(eligible(OrderStatus.SHIPPED, null)).isTrue();
        assertThat(eligible(OrderStatus.CANCELLED, null)).isFalse();
        assertThat(eligible(OrderStatus.REFUNDING, null)).isFalse();
        assertThat(eligible(OrderStatus.PARTIALLY_REFUNDED, null)).isTrue();
        assertThat(eligible(OrderStatus.REFUNDED, null)).isFalse();
    }

    private boolean eligible(OrderStatus status, Instant deliveredAt) {
        CustomerOrder order = order(status, deliveredAt);
        return refundService.checkEligibility(order.getOrderNo(), "CUST-001").eligible();
    }

    private CustomerOrder order(OrderStatus status, Instant deliveredAt) {
        CustomerOrder order = new CustomerOrder();
        order.setOrderNo("ORD-ELIG-" + System.nanoTime());
        order.setCustomerNo("CUST-001");
        order.setStatus(status);
        order.setTotalAmount(new BigDecimal("50.00"));
        order.setCurrency("CNY");
        order.setItemSummary("资格测试商品 x1");
        order.setPaidAt(Instant.now().minus(Duration.ofDays(3)));
        order.setDeliveredAt(deliveredAt);
        return orderRepository.save(order);
    }
}
