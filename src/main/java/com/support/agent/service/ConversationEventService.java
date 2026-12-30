package com.support.agent.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.config.AgentProperties;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Bridges the conversation event bus to Server-Sent Events. Clients subscribe to
 * {@code /api/v1/chat/{conversationId}/events}; human replies and approval/refund system messages
 * are pushed as {@code message} events without the customer having to send another message.
 *
 * <p>Subscriptions send periodic SSE heartbeat comments so proxies do not drop idle connections,
 * serialize all writes per emitter, and unsubscribe / complete on send failure, timeout or
 * completion. Missed events are recovered by clients via the {@code afterId}/{@code since}
 * history endpoint after reconnect.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConversationEventService {

    private static final long MIN_HEARTBEAT_MILLIS = 1000L;

    private final ConversationEventBus eventBus;
    private final ObjectMapper objectMapper;
    private final AgentProperties agentProperties;

    private ScheduledExecutorService heartbeatScheduler;

    @PostConstruct
    void startHeartbeatScheduler() {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "conversation-sse-heartbeat");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.setRemoveOnCancelPolicy(true);
        heartbeatScheduler = scheduler;
    }

    @PreDestroy
    void stopHeartbeatScheduler() {
        if (heartbeatScheduler != null) {
            heartbeatScheduler.shutdownNow();
        }
    }

    public SseEmitter subscribe(String conversationId) {
        ConversationEventsSubscription subscription = new ConversationEventsSubscription(conversationId);
        subscription.start();
        return subscription.emitter();
    }

    private final class ConversationEventsSubscription {

        private final String conversationId;
        private final SseEmitter emitter =
                new SseEmitter(agentProperties.getConversationEventsTimeout().toMillis());
        private final Object sendLock = new Object();
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private ConversationEventBus.Subscription busSubscription;
        private ScheduledFuture<?> heartbeatFuture;

        private ConversationEventsSubscription(String conversationId) {
            this.conversationId = conversationId;
        }

        SseEmitter emitter() {
            return emitter;
        }

        void start() {
            busSubscription = eventBus.subscribe(conversationId, message -> sendEvent("message", message));
            emitter.onCompletion(this::close);
            emitter.onTimeout(() -> {
                close();
                completeQuietly();
            });
            emitter.onError(error -> {
                close();
                log.debug("Conversation SSE error for {}: {}", conversationId,
                        error == null ? "unknown" : error.getMessage());
            });
            heartbeatFuture = scheduleHeartbeat();
            sendEvent("connected", Map.of("conversationId", conversationId));
        }

        private ScheduledFuture<?> scheduleHeartbeat() {
            Duration interval = agentProperties.getConversationEventsHeartbeat();
            if (interval == null || interval.isZero() || interval.isNegative() || heartbeatScheduler == null) {
                return null;
            }
            long intervalMillis = Math.max(MIN_HEARTBEAT_MILLIS, interval.toMillis());
            return heartbeatScheduler.scheduleAtFixedRate(() -> {
                if (!closed.get()) {
                    send(SseEmitter.event().comment("heartbeat"), "heartbeat");
                }
            }, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
        }

        private void sendEvent(String event, Object data) {
            try {
                String json = objectMapper.writeValueAsString(data);
                send(SseEmitter.event().name(event).data(json, MediaType.APPLICATION_JSON), "event '" + event + "'");
            } catch (Exception ex) {
                log.debug("Failed to serialize conversation SSE event '{}': {}", event, ex.getMessage());
            }
        }

        private void send(SseEmitter.SseEventBuilder event, String description) {
            if (closed.get()) {
                return;
            }
            try {
                synchronized (sendLock) {
                    if (closed.get()) {
                        return;
                    }
                    emitter.send(event);
                }
            } catch (IOException | RuntimeException ex) {
                log.debug("Failed to send conversation SSE {} for {}: {}", description, conversationId,
                        ex.getMessage());
                close();
                completeQuietly();
            }
        }

        private void completeQuietly() {
            try {
                emitter.complete();
            } catch (Exception ex) {
                log.debug("Failed to complete conversation SSE emitter for {}: {}", conversationId, ex.getMessage());
            }
        }

        private void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            ScheduledFuture<?> heartbeat = heartbeatFuture;
            if (heartbeat != null) {
                heartbeat.cancel(false);
            }
            ConversationEventBus.Subscription subscription = busSubscription;
            if (subscription != null) {
                subscription.close();
            }
        }
    }
}
