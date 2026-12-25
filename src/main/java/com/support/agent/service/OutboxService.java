package com.support.agent.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.model.entity.OutboxEvent;
import com.support.agent.model.enums.OutboxStatus;
import com.support.agent.repository.OutboxEventRepository;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Minimal transactional outbox. Events are written in the same transaction as the business state
 * change and processed asynchronously by a polling dispatcher.
 */
@Service
@RequiredArgsConstructor
public class OutboxService {

    public static final String REFUND_EXECUTION_REQUESTED = "REFUND_EXECUTION_REQUESTED";

    private static final Logger log = LoggerFactory.getLogger(OutboxService.class);

    private final OutboxEventRepository outboxRepository;
    private final ObjectMapper objectMapper;

    @Transactional
    public OutboxEvent enqueueOnce(String eventType, String aggregateKey, Map<String, Object> payload) {
        return outboxRepository.findByEventTypeAndAggregateKey(eventType, aggregateKey)
                .orElseGet(() -> {
                    OutboxEvent event = new OutboxEvent();
                    event.setEventType(eventType);
                    event.setAggregateKey(aggregateKey);
                    event.setPayload(writePayload(payload));
                    event.setStatus(OutboxStatus.NEW);
                    event.setRetryCount(0);
                    return outboxRepository.save(event);
                });
    }

    private String writePayload(Map<String, Object> payload) {
        if (payload == null || payload.isEmpty()) {
            return "{}";
        }
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            log.warn("Failed to serialize outbox payload", ex);
            return "{}";
        }
    }
}
