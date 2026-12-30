package com.support.agent.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.model.dto.chat.MessageView;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Component;

/**
 * Redis Pub/Sub backed conversation event bus so SSE connections on any instance receive messages
 * published by any other instance. Delivery is best-effort (at-most-once): clients catch up via
 * the {@code afterId}/{@code since} history endpoint after reconnect. When Redis is unavailable the
 * publish degrades to instance-local delivery.
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "app.events", name = "bus", havingValue = "redis")
public class RedisConversationEventBus implements ConversationEventBus {

    static final String CHANNEL_PREFIX = "chat:events:";

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final RedisConnectionFactory connectionFactory;
    private final LocalConversationSubscribers subscribers = new LocalConversationSubscribers();
    private RedisMessageListenerContainer container;

    @Autowired
    public RedisConversationEventBus(StringRedisTemplate redisTemplate, ObjectMapper objectMapper,
                                     RedisConnectionFactory connectionFactory) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.connectionFactory = connectionFactory;
    }

    RedisConversationEventBus(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this(redisTemplate, objectMapper, null);
    }

    @PostConstruct
    void start() {
        container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener(this::onMessage, new PatternTopic(CHANNEL_PREFIX + "*"));
        try {
            container.afterPropertiesSet();
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to initialize Redis conversation event listener", ex);
        }
        container.start();
    }

    @PreDestroy
    void stop() {
        if (container != null) {
            try {
                container.destroy();
            } catch (Exception ex) {
                log.debug("Failed to stop Redis conversation event listener: {}", ex.getMessage());
            }
        }
    }

    @Override
    public Subscription subscribe(String conversationId, Consumer<MessageView> listener) {
        return subscribers.subscribe(conversationId, listener);
    }

    @Override
    public void publish(String conversationId, MessageView message) {
        try {
            String payload = objectMapper.writeValueAsString(message);
            redisTemplate.convertAndSend(channel(conversationId), payload);
        } catch (Exception ex) {
            log.warn("Redis conversation event publish failed for {}; delivering locally: {}",
                    conversationId, ex.getMessage());
            subscribers.dispatch(conversationId, message);
        }
    }

    void onMessage(Message message, byte[] pattern) {
        String channel = new String(message.getChannel(), StandardCharsets.UTF_8);
        if (!channel.startsWith(CHANNEL_PREFIX)) {
            return;
        }
        String conversationId = channel.substring(CHANNEL_PREFIX.length());
        try {
            MessageView view = objectMapper.readValue(message.getBody(), MessageView.class);
            subscribers.dispatch(conversationId, view);
        } catch (Exception ex) {
            log.warn("Failed to handle conversation event on {}: {}", channel, ex.getMessage());
        }
    }

    private static String channel(String conversationId) {
        return CHANNEL_PREFIX + conversationId;
    }
}
