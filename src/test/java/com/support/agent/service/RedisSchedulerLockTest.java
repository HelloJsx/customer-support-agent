package com.support.agent.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

class RedisSchedulerLockTest {

    private static final String KEY = "scheduler:lock:refund-outbox-poll";

    @Test
    @SuppressWarnings("unchecked")
    void runsTaskAndReleasesLockWhenAcquired() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        RedisSchedulerLock lock = new RedisSchedulerLock(redisTemplate);
        AtomicBoolean ran = new AtomicBoolean(false);

        lock.runExclusive("refund-outbox-poll", Duration.ofSeconds(60), () -> ran.set(true));

        assertThat(ran).isTrue();
        verify(valueOps).setIfAbsent(eq(KEY), anyString(), eq(Duration.ofSeconds(60)));
        verify(redisTemplate).execute(any(RedisScript.class), eq(List.of(KEY)), anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void skipsTaskWhenAnotherInstanceHoldsLock() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(false);
        RedisSchedulerLock lock = new RedisSchedulerLock(redisTemplate);
        AtomicBoolean ran = new AtomicBoolean(false);

        lock.runExclusive("refund-outbox-poll", Duration.ofSeconds(60), () -> ran.set(true));

        assertThat(ran).isFalse();
        verify(redisTemplate, never()).execute(any(RedisScript.class), eq(List.of(KEY)), anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void releasesLockWhenTaskThrows() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        RedisSchedulerLock lock = new RedisSchedulerLock(redisTemplate);

        assertThatThrownBy(() -> lock.runExclusive("refund-outbox-poll", Duration.ofSeconds(60), () -> {
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class);

        verify(redisTemplate).execute(any(RedisScript.class), eq(List.of(KEY)), anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void runsTaskWithoutLockWhenRedisIsUnavailable() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenThrow(new RuntimeException("redis down"));
        RedisSchedulerLock lock = new RedisSchedulerLock(redisTemplate);
        AtomicBoolean ran = new AtomicBoolean(false);

        lock.runExclusive("refund-outbox-poll", Duration.ofSeconds(60), () -> ran.set(true));

        assertThat(ran).isTrue();
        verify(redisTemplate, never()).execute(any(RedisScript.class), anyList(), anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void releaseFailureDoesNotFailCompletedTask() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        when(redisTemplate.execute(any(RedisScript.class), eq(List.of(KEY)), anyString()))
                .thenThrow(new RuntimeException("redis down"));
        RedisSchedulerLock lock = new RedisSchedulerLock(redisTemplate);
        AtomicBoolean ran = new AtomicBoolean(false);

        lock.runExclusive("refund-outbox-poll", Duration.ofSeconds(60), () -> ran.set(true));

        assertThat(ran).isTrue();
    }
}
