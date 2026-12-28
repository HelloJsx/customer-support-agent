package com.support.agent.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

class RedisConversationMemoryLockTest {

    @Test
    @SuppressWarnings("unchecked")
    void acquiresDistributedLockAndReleasesWithLuaScript() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        RedisConversationMemoryLock lock = new RedisConversationMemoryLock(redisTemplate);

        String result = lock.execute("conv-1", () -> "ok");

        assertThat(result).isEqualTo("ok");
        verify(valueOps).setIfAbsent(eq("chat:memory:lock:conv-1"), anyString(), eq(Duration.ofSeconds(5)));
        verify(redisTemplate).execute(any(RedisScript.class), eq(List.of("chat:memory:lock:conv-1")),
                anyString());
    }

    @Test
    void degradesWhenRedisIsUnavailable() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        when(redisTemplate.opsForValue()).thenThrow(new RuntimeException("redis down"));
        RedisConversationMemoryLock lock = new RedisConversationMemoryLock(redisTemplate);

        String result = lock.execute("conv-2", () -> "ok");

        assertThat(result).isEqualTo("ok");
    }
}
