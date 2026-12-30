package com.support.agent.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

@ExtendWith(MockitoExtension.class)
class RedisChatAdmissionBackendTest {

    @Mock
    private StringRedisTemplate redisTemplate;

    private RedisChatAdmissionBackend backend;

    @BeforeEach
    void setUp() {
        backend = new RedisChatAdmissionBackend(redisTemplate);
    }

    @Test
    void concurrencyAcquireIncrementsCounterWithTtl() {
        when(redisTemplate.execute(any(RedisScript.class),
                eq(List.of("chat:limits:concurrency:CUST-001")), eq("1"), eq("60000"))).thenReturn(1L);

        assertThat(backend.tryAcquireConcurrency("CUST-001", 1, Duration.ofSeconds(60))).isTrue();
    }

    @Test
    void concurrencyAcquireReturnsFalseWhenLimitReached() {
        when(redisTemplate.execute(any(RedisScript.class),
                eq(List.of("chat:limits:concurrency:CUST-001")), eq("2"), eq("600000"))).thenReturn(0L);

        assertThat(backend.tryAcquireConcurrency("CUST-001", 2, Duration.ofMinutes(10))).isFalse();
    }

    @Test
    void releaseDecrementsConcurrencyCounter() {
        backend.releaseConcurrency("CUST-001");

        verify(redisTemplate).execute(any(RedisScript.class), eq(List.of("chat:limits:concurrency:CUST-001")));
    }

    @Test
    void rateLimitAddsTimestampWithinSlidingWindow() {
        when(redisTemplate.execute(any(RedisScript.class), eq(List.of("chat:limits:rate:CUST-001")),
                eq("1000"), eq("60000"), eq("2"), any(String.class))).thenReturn(1L);

        assertThat(backend.tryAcquireRequest("CUST-001", 2, 1000L, 60000L)).isTrue();
    }

    @Test
    void rateLimitRejectsWhenWindowIsFull() {
        when(redisTemplate.execute(any(RedisScript.class), eq(List.of("chat:limits:rate:CUST-001")),
                eq("1000"), eq("60000"), eq("2"), any(String.class))).thenReturn(0L);

        assertThat(backend.tryAcquireRequest("CUST-001", 2, 1000L, 60000L)).isFalse();
    }
}
