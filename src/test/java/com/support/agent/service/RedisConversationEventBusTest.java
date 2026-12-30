package com.support.agent.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.model.dto.chat.MessageView;
import com.support.agent.model.enums.MessageRole;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.core.StringRedisTemplate;

class RedisConversationEventBusTest {

    private final StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
    private RedisConversationEventBus bus;

    @BeforeEach
    void setUp() {
        bus = new RedisConversationEventBus(redisTemplate, objectMapper);
    }

    @Test
    void publishSendsToRedisAndIncomingMessageIsDispatchedToLocalSubscribers() throws Exception {
        List<MessageView> received = new ArrayList<>();
        bus.subscribe("conv-1", received::add);
        MessageView view = view("人工客服回复");

        bus.publish("conv-1", view);

        String payload = objectMapper.writeValueAsString(view);
        verify(redisTemplate).convertAndSend("chat:events:conv-1", payload);
        assertThat(received).isEmpty();

        bus.onMessage(message("chat:events:conv-1", payload), null);

        assertThat(received).containsExactly(view);
    }

    @Test
    void publishFallsBackToLocalDeliveryWhenRedisIsUnavailable() {
        when(redisTemplate.convertAndSend(anyString(), anyString()))
                .thenThrow(new RuntimeException("redis down"));
        List<MessageView> received = new ArrayList<>();
        bus.subscribe("conv-1", received::add);
        MessageView view = view("降级本地投递");

        bus.publish("conv-1", view);

        assertThat(received).containsExactly(view);
    }

    @Test
    void closedSubscriptionStopsReceivingEvents() throws Exception {
        List<MessageView> received = new ArrayList<>();
        ConversationEventBus.Subscription subscription = bus.subscribe("conv-1", received::add);
        subscription.close();

        String payload = objectMapper.writeValueAsString(view("不应收到"));
        bus.onMessage(message("chat:events:conv-1", payload), null);

        assertThat(received).isEmpty();
    }

    @Test
    void eventsForOtherConversationsAreIgnored() throws Exception {
        List<MessageView> received = new ArrayList<>();
        bus.subscribe("conv-1", received::add);

        String payload = objectMapper.writeValueAsString(view("其他会话"));
        bus.onMessage(message("chat:events:conv-2", payload), null);

        assertThat(received).isEmpty();
    }

    private Message message(String channel, String payload) {
        return new Message() {
            @Override
            public byte[] getBody() {
                return payload.getBytes(StandardCharsets.UTF_8);
            }

            @Override
            public byte[] getChannel() {
                return channel.getBytes(StandardCharsets.UTF_8);
            }
        };
    }

    private MessageView view(String content) {
        return new MessageView(UUID.randomUUID(), MessageRole.HUMAN_AGENT, content, "staff-agent",
                List.of(), Instant.parse("2026-01-01T00:00:00Z"));
    }
}
