package com.support.agent.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.common.exception.BusinessException;
import com.support.agent.common.exception.ErrorCode;
import com.support.agent.config.ChatConsistencyProperties;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.entity.ChatIdempotencyRecord;
import com.support.agent.model.enums.ChatIdempotencyStatus;
import com.support.agent.repository.ChatIdempotencyRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

/**
 * Persists client message ids per customer so retries of the same message produce exactly one
 * business turn. Concurrent duplicates wait for the in-flight turn and receive the stored response;
 * a duplicate with different message content or a different explicitly requested conversation is
 * rejected.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatIdempotencyService {

    private final ChatIdempotencyRepository idempotencyRepository;
    private final PlatformTransactionManager transactionManager;
    private final ObjectMapper objectMapper;
    private final ChatConsistencyProperties properties;

    public Reservation reserve(ChatRequest request) {
        if (request == null || !StringUtils.hasText(request.clientMessageId())) {
            return Reservation.passthrough();
        }
        String customerNo = request.customerNo();
        String clientMessageId = request.clientMessageId().trim();
        if (clientMessageId.length() > 128) {
            throw BusinessException.badRequest("clientMessageId 长度不能超过 128");
        }
        String messageHash = hash(request.message());
        long deadline = System.nanoTime() + properties.getIdempotencyWait().toNanos();
        while (true) {
            Optional<ChatIdempotencyRecord> existing =
                    idempotencyRepository.findByCustomerNoAndClientMessageId(customerNo, clientMessageId);
            if (existing.isPresent()) {
                ChatIdempotencyRecord record = existing.get();
                if (!record.getMessageHash().equals(messageHash)) {
                    throw BusinessException.badRequest(
                            "clientMessageId 已被用于不同的消息内容: " + clientMessageId);
                }
                if (StringUtils.hasText(request.conversationId())
                        && StringUtils.hasText(record.getConversationId())
                        && !request.conversationId().equals(record.getConversationId())) {
                    throw BusinessException.badRequest(
                            "clientMessageId 对应的会话不一致: " + clientMessageId);
                }
                if (record.getStatus() == ChatIdempotencyStatus.COMPLETED
                        && StringUtils.hasText(record.getResponseJson())) {
                    return Reservation.replay(deserialize(record.getResponseJson()));
                }
                Instant staleBefore = Instant.now().minus(properties.getIdempotencyProcessingTimeout());
                if (record.getUpdatedAt() != null && record.getUpdatedAt().isBefore(staleBefore)) {
                    int deleted = idempotencyRepository.deleteStaleProcessing(
                            record.getId(), ChatIdempotencyStatus.PROCESSING, staleBefore);
                    if (deleted > 0) {
                        log.warn("Reclaimed stale chat idempotency record: customer={}, clientMessageId={}",
                                customerNo, clientMessageId);
                    }
                    continue;
                }
                if (System.nanoTime() >= deadline) {
                    throw BusinessException.invalidState(
                            "相同 clientMessageId 的请求正在处理中，请稍后重试: " + clientMessageId);
                }
                sleepBriefly();
                continue;
            }
            try {
                ChatIdempotencyRecord created = new TransactionTemplate(transactionManager).execute(status -> {
                    ChatIdempotencyRecord record = new ChatIdempotencyRecord();
                    record.setCustomerNo(customerNo);
                    record.setClientMessageId(clientMessageId);
                    record.setConversationId(StringUtils.hasText(request.conversationId())
                            ? request.conversationId() : null);
                    record.setMessageHash(messageHash);
                    record.setStatus(ChatIdempotencyStatus.PROCESSING);
                    return idempotencyRepository.saveAndFlush(record);
                });
                if (created == null) {
                    throw new IllegalStateException("Failed to reserve chat idempotency record");
                }
                return new Reservation(created.getId(), null);
            } catch (DataIntegrityViolationException ex) {
                // Another instance inserted the same key concurrently; re-read and wait/replay.
            }
        }
    }

    /**
     * Marks the reservation completed inside the caller's persistence transaction so the stored
     * response commits atomically with the business turn.
     */
    public void completeInTransaction(UUID recordId, String conversationId, ChatResponse response) {
        if (recordId == null) {
            return;
        }
        String json;
        try {
            json = objectMapper.writeValueAsString(response);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize idempotent chat response", ex);
        }
        int updated = idempotencyRepository.complete(
                recordId,
                ChatIdempotencyStatus.PROCESSING,
                ChatIdempotencyStatus.COMPLETED,
                conversationId,
                json,
                Instant.now());
        if (updated <= 0) {
            log.warn("Chat idempotency record was not completed (already released?): {}", recordId);
        }
    }

    public void completeStandalone(UUID recordId, String conversationId, ChatResponse response) {
        if (recordId == null) {
            return;
        }
        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                completeInTransaction(recordId, conversationId, response));
    }

    public void release(UUID recordId) {
        if (recordId == null) {
            return;
        }
        try {
            new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                    idempotencyRepository.deleteProcessing(
                            recordId, ChatIdempotencyStatus.PROCESSING));
        } catch (RuntimeException ex) {
            log.warn("Failed to release chat idempotency record {}: {}", recordId, ex.getMessage());
        }
    }

    private ChatResponse deserialize(String json) {
        try {
            return objectMapper.readValue(json, ChatResponse.class);
        } catch (JsonProcessingException ex) {
            log.error("Failed to deserialize stored idempotent chat response", ex);
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "重复请求的结果读取失败");
        }
    }

    private String hash(String message) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(
                    digest.digest((message == null ? "" : message).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private void sleepBriefly() {
        try {
            Thread.sleep(25L);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw BusinessException.invalidState("等待相同请求处理被中断");
        }
    }

    public record Reservation(UUID recordId, ChatResponse replayResponse) {

        public static Reservation passthrough() {
            return new Reservation(null, null);
        }

        public static Reservation replay(ChatResponse response) {
            return new Reservation(null, response);
        }

        public boolean replay() {
            return replayResponse != null;
        }

        public boolean tracked() {
            return recordId != null;
        }
    }
}
