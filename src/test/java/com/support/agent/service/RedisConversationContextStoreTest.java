package com.support.agent.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.agent.ConversationContextState;
import com.support.agent.config.MemoryProperties;
import com.support.agent.model.enums.Intent;
import com.support.agent.model.enums.PendingClarification;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

@ExtendWith(MockitoExtension.class)
class RedisConversationContextStoreTest {

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private HashOperations<String, Object, Object> hashOperations;

    private final MemoryProperties properties = new MemoryProperties();
    private RedisConversationContextStore store;

    @BeforeEach
    void setUp() {
        properties.setTtl(Duration.ofMinutes(30));
        store = new RedisConversationContextStore(redisTemplate, properties, new ObjectMapper());
    }

    @Test
    @SuppressWarnings("unchecked")
    void savesFieldsAsHashAndReadsThemBack() {
        when(redisTemplate.opsForHash()).thenReturn(hashOperations);
        ConversationContextState state = ConversationContextState.empty()
                .withLastOrderNo("ORD-2026001")
                .withLastIntent(Intent.ORDER)
                .withPendingClarification(PendingClarification.AWAITING_REFUND_ORDER_NO)
                .withActiveTicket(Intent.ORDER, "ticket-1");

        store.save("conv-1", state);

        ArgumentCaptor<Map<String, String>> fieldsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(hashOperations).putAll(eq("chat:context:conv-1"), fieldsCaptor.capture());
        Map<String, String> fields = fieldsCaptor.getValue();
        assertThat(fields)
                .containsEntry("lastOrderNo", "ORD-2026001")
                .containsEntry("lastIntent", "ORDER")
                .containsEntry("pendingClarification", "AWAITING_REFUND_ORDER_NO")
                .containsKey("activeTicketIdByDomain");
        verify(redisTemplate).expire("chat:context:conv-1", Duration.ofMinutes(30));

        Map<Object, Object> stored = new HashMap<>(fields);
        when(hashOperations.entries("chat:context:conv-1")).thenReturn(stored);

        ConversationContextState loaded = store.get("conv-1");

        assertThat(loaded.lastOrderNo()).isEqualTo("ORD-2026001");
        assertThat(loaded.lastIntent()).isEqualTo(Intent.ORDER);
        assertThat(loaded.pendingClarification()).isEqualTo(PendingClarification.AWAITING_REFUND_ORDER_NO);
        assertThat(loaded.activeTicketIdByDomain()).containsEntry(Intent.ORDER, "ticket-1");
    }

    @Test
    void fallsBackToLocalMemoryWhenRedisIsUnavailable() {
        when(redisTemplate.opsForHash()).thenThrow(new RuntimeException("redis down"));
        ConversationContextState state = ConversationContextState.empty().withLastOrderNo("ORD-2026002");

        store.save("conv-2", state);
        ConversationContextState loaded = store.get("conv-2");

        assertThat(loaded).isEqualTo(state);
    }
}
