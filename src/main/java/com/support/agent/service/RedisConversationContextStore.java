package com.support.agent.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.agent.ConversationContextState;
import com.support.agent.config.MemoryProperties;
import com.support.agent.model.enums.Intent;
import com.support.agent.model.enums.PendingClarification;
import java.math.BigDecimal;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Redis Hash backed conversation slots with TTL. Redis outages degrade to an instance-local
 * in-memory fallback instead of failing the chat request.
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "app.memory", name = "store", havingValue = "redis")
public class RedisConversationContextStore implements ConversationContextStore {

    private static final String KEY_PREFIX = "chat:context:";
    private static final String FIELD_LAST_ORDER_NO = "lastOrderNo";
    private static final String FIELD_LAST_INTENT = "lastIntent";
    private static final String FIELD_PENDING_CLARIFICATION = "pendingClarification";
    private static final String FIELD_PENDING_REFUND_AMOUNT = "pendingRefundAmount";
    private static final String FIELD_TURN_SEQ = "turnSeq";
    private static final String FIELD_ACTIVE_TICKETS = "activeTicketIdByDomain";
    private static final List<String> ALL_FIELDS = List.of(
            FIELD_LAST_ORDER_NO, FIELD_LAST_INTENT, FIELD_PENDING_CLARIFICATION,
            FIELD_PENDING_REFUND_AMOUNT, FIELD_TURN_SEQ, FIELD_ACTIVE_TICKETS);
    private static final TypeReference<Map<String, String>> STRING_MAP = new TypeReference<>() {
    };

    private final StringRedisTemplate redisTemplate;
    private final MemoryProperties properties;
    private final ObjectMapper objectMapper;
    private final Map<String, ConversationContextState> localFallback = new ConcurrentHashMap<>();

    @Override
    public ConversationContextState get(String conversationId) {
        if (!StringUtils.hasText(conversationId)) {
            return ConversationContextState.empty();
        }
        try {
            Map<Object, Object> entries = redisTemplate.opsForHash().entries(key(conversationId));
            if (entries == null || entries.isEmpty()) {
                return ConversationContextState.empty();
            }
            return fromHash(entries);
        } catch (Exception ex) {
            log.warn("Failed to read conversation context {}: {}", conversationId, ex.getMessage());
            return localFallback.getOrDefault(conversationId, ConversationContextState.empty());
        }
    }

    @Override
    public void save(String conversationId, ConversationContextState state) {
        if (!StringUtils.hasText(conversationId)) {
            return;
        }
        ConversationContextState safeState = state == null ? ConversationContextState.empty() : state;
        localFallback.put(conversationId, safeState);
        try {
            String key = key(conversationId);
            Map<String, String> fields = toHash(safeState);
            if (!fields.isEmpty()) {
                redisTemplate.opsForHash().putAll(key, fields);
            }
            for (String field : ALL_FIELDS) {
                if (!fields.containsKey(field)) {
                    redisTemplate.opsForHash().delete(key, field);
                }
            }
            if (properties.getTtl() != null) {
                redisTemplate.expire(key, properties.getTtl());
            }
        } catch (Exception ex) {
            log.warn("Failed to persist conversation context {}: {}", conversationId, ex.getMessage());
        }
    }

    @Override
    public void clear(String conversationId) {
        if (!StringUtils.hasText(conversationId)) {
            return;
        }
        localFallback.remove(conversationId);
        try {
            redisTemplate.delete(key(conversationId));
        } catch (Exception ex) {
            log.warn("Failed to clear conversation context {}: {}", conversationId, ex.getMessage());
        }
    }

    private Map<String, String> toHash(ConversationContextState state) {
        Map<String, String> fields = new java.util.LinkedHashMap<>();
        if (StringUtils.hasText(state.lastOrderNo())) {
            fields.put(FIELD_LAST_ORDER_NO, state.lastOrderNo());
        }
        if (state.lastIntent() != null) {
            fields.put(FIELD_LAST_INTENT, state.lastIntent().name());
        }
        if (state.pendingClarification() != null) {
            fields.put(FIELD_PENDING_CLARIFICATION, state.pendingClarification().name());
        }
        if (state.pendingRefundAmount() != null) {
            fields.put(FIELD_PENDING_REFUND_AMOUNT, state.pendingRefundAmount().toPlainString());
        }
        if (state.turnSeq() > 0) {
            fields.put(FIELD_TURN_SEQ, Long.toString(state.turnSeq()));
        }
        if (!state.activeTicketIdByDomain().isEmpty()) {
            try {
                fields.put(FIELD_ACTIVE_TICKETS, objectMapper.writeValueAsString(state.activeTicketIdByDomain()));
            } catch (Exception ex) {
                log.debug("Failed to serialize active tickets for {}: {}", state, ex.getMessage());
            }
        }
        return fields;
    }

    private ConversationContextState fromHash(Map<Object, Object> entries) {
        String lastOrderNo = text(entries.get(FIELD_LAST_ORDER_NO));
        Intent lastIntent = parseIntent(text(entries.get(FIELD_LAST_INTENT)));
        PendingClarification pending = parsePendingClarification(text(entries.get(FIELD_PENDING_CLARIFICATION)));
        BigDecimal pendingRefundAmount = parseAmount(text(entries.get(FIELD_PENDING_REFUND_AMOUNT)));
        long turnSeq = parseLong(text(entries.get(FIELD_TURN_SEQ)));
        Map<Intent, String> activeTickets = parseActiveTickets(text(entries.get(FIELD_ACTIVE_TICKETS)));
        return new ConversationContextState(lastOrderNo, lastIntent, pending, pendingRefundAmount,
                activeTickets, turnSeq);
    }

    private long parseLong(String value) {
        if (!StringUtils.hasText(value)) {
            return 0L;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ex) {
            return 0L;
        }
    }

    private BigDecimal parseAmount(String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        try {
            return new BigDecimal(value);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private String text(Object value) {
        return value == null ? null : value.toString();
    }

    private Intent parseIntent(String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        try {
            return Intent.valueOf(value);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private PendingClarification parsePendingClarification(String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        try {
            return PendingClarification.valueOf(value);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private Map<Intent, String> parseActiveTickets(String json) {
        if (!StringUtils.hasText(json)) {
            return Map.of();
        }
        try {
            Map<String, String> raw = objectMapper.readValue(json, STRING_MAP);
            EnumMap<Intent, String> result = new EnumMap<>(Intent.class);
            raw.forEach((intentName, ticketId) -> {
                try {
                    result.put(Intent.valueOf(intentName), ticketId);
                } catch (IllegalArgumentException ignored) {
                    // Ignore unknown intent domains from older/newer deployments.
                }
            });
            return result;
        } catch (Exception ex) {
            log.warn("Failed to parse active tickets JSON: {}", ex.getMessage());
            return Map.of();
        }
    }

    private String key(String conversationId) {
        return KEY_PREFIX + conversationId;
    }
}
