package com.support.agent.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.support.agent.common.exception.BusinessException;
import com.support.agent.common.exception.ErrorCode;
import com.support.agent.config.ChatLimitProperties;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

class ChatAdmissionServiceTest {

    @Test
    void concurrencyLimitRejectsSecondInFlightRequestAndReleasesSlot() {
        ChatLimitProperties properties = properties(1, 100, Duration.ofMinutes(1));
        ChatAdmissionService service = new ChatAdmissionService(properties);

        ChatAdmissionService.Permit first = service.acquire("CUST-001");
        assertThatThrownBy(() -> service.acquire("CUST-001"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).errorCode())
                        .isEqualTo(ErrorCode.CHAT_CONCURRENCY_LIMITED));

        // Other customers have independent concurrency slots.
        ChatAdmissionService.Permit other = service.acquire("CUST-002");
        other.close();

        first.close();
        first.close(); // release is idempotent
        ChatAdmissionService.Permit second = service.acquire("CUST-001");
        second.close();
    }

    @Test
    void rateLimitUsesSlidingWindowPerCustomer() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        ChatLimitProperties properties = properties(10, 2, Duration.ofSeconds(60));
        ChatAdmissionService service = new ChatAdmissionService(properties, clock);

        service.acquire("CUST-001").close();
        service.acquire("CUST-001").close();
        assertThatThrownBy(() -> service.acquire("CUST-001"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).errorCode())
                        .isEqualTo(ErrorCode.CHAT_RATE_LIMITED));

        // Other customers are unaffected.
        service.acquire("CUST-002").close();

        clock.advance(Duration.ofSeconds(61));
        service.acquire("CUST-001").close();
    }

    @Test
    void rateLimitedRequestReleasesConcurrencySlot() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        ChatLimitProperties properties = properties(1, 1, Duration.ofSeconds(60));
        ChatAdmissionService service = new ChatAdmissionService(properties, clock);

        service.acquire("CUST-001").close();
        assertThatThrownBy(() -> service.acquire("CUST-001"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).errorCode())
                        .isEqualTo(ErrorCode.CHAT_RATE_LIMITED));

        clock.advance(Duration.ofSeconds(61));
        // If the rejected request leaked its concurrency slot this would fail with 42901.
        ChatAdmissionService.Permit permit = service.acquire("CUST-001");
        permit.close();
    }

    @Test
    void disabledLimitsAllowAllRequests() {
        ChatLimitProperties properties = properties(1, 1, Duration.ofMinutes(1));
        properties.setEnabled(false);
        ChatAdmissionService service = new ChatAdmissionService(properties);

        ChatAdmissionService.Permit one = service.acquire("CUST-001");
        ChatAdmissionService.Permit two = service.acquire("CUST-001");
        one.close();
        two.close();
    }

    @Test
    void redisStoreDegradesToLocalCountersWhenRedisIsUnavailable() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        ChatLimitProperties properties = properties(1, 2, Duration.ofSeconds(60));
        properties.setStore("redis");
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new RuntimeException("redis down"));
        ChatAdmissionService service = new ChatAdmissionService(properties, clock, redisTemplate);

        ChatAdmissionService.Permit permit = service.acquire("CUST-001");
        assertThatThrownBy(() -> service.acquire("CUST-001"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).errorCode())
                        .isEqualTo(ErrorCode.CHAT_CONCURRENCY_LIMITED));

        permit.close();
        service.acquire("CUST-001").close();
        assertThatThrownBy(() -> service.acquire("CUST-001"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).errorCode())
                        .isEqualTo(ErrorCode.CHAT_RATE_LIMITED));
    }

    @Test
    void tracksActiveRequestsUntilPermitReleased() {
        ChatLimitProperties properties = properties(1, 100, Duration.ofMinutes(1));
        ChatAdmissionService service = new ChatAdmissionService(properties);

        assertThat(service.activeRequests()).isZero();
        ChatAdmissionService.Permit first = service.acquire("CUST-001");
        assertThat(service.activeRequests()).isEqualTo(1);

        assertThatThrownBy(() -> service.acquire("CUST-001"))
                .isInstanceOf(BusinessException.class);
        assertThat(service.activeRequests()).isEqualTo(1);

        ChatAdmissionService.Permit other = service.acquire("CUST-002");
        assertThat(service.activeRequests()).isEqualTo(2);

        first.close();
        first.close();
        assertThat(service.activeRequests()).isEqualTo(1);
        other.close();
        assertThat(service.activeRequests()).isZero();
    }

    @Test
    void tracksActiveRequestsWhenLimitsAreDisabled() {
        ChatLimitProperties properties = properties(1, 1, Duration.ofMinutes(1));
        properties.setEnabled(false);
        ChatAdmissionService service = new ChatAdmissionService(properties);

        ChatAdmissionService.Permit permit = service.acquire("CUST-001");
        assertThat(service.activeRequests()).isEqualTo(1);
        permit.close();
        assertThat(service.activeRequests()).isZero();
    }

    private ChatLimitProperties properties(int maxConcurrent, int maxRequests, Duration window) {
        ChatLimitProperties properties = new ChatLimitProperties();
        properties.setEnabled(true);
        properties.setMaxConcurrentPerCustomer(maxConcurrent);
        properties.setMaxRequestsPerWindow(maxRequests);
        properties.setWindow(window);
        return properties;
    }

    private static final class MutableClock extends Clock {

        private Instant now;

        private MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
