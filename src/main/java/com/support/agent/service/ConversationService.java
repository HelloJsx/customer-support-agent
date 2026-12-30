package com.support.agent.service;

import com.support.agent.common.exception.BusinessException;
import com.support.agent.model.entity.Conversation;
import com.support.agent.model.enums.ConversationStatus;
import com.support.agent.repository.ConversationRepository;
import java.time.Instant;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

@Service
@RequiredArgsConstructor
public class ConversationService {

    private static final Pattern CONVERSATION_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,63}");

    private final ConversationRepository conversationRepository;
    private final PlatformTransactionManager transactionManager;

    public Conversation getOrCreate(String conversationId, String customerNo) {
        if (StringUtils.hasText(conversationId)) {
            validateConversationId(conversationId);
            Conversation existing = conversationRepository.findById(conversationId).orElse(null);
            if (existing != null) {
                requireOwned(existing, customerNo);
                return existing;
            }
            return createWithRetry(conversationId, customerNo);
        }
        return createWithRetry(UUID.randomUUID().toString(), customerNo);
    }

    /**
     * Allocates the next monotonic turn sequence for a conversation in a short transaction.
     * Callers serialize turns per conversation with a non-database lock; this sequence is also
     * stored in the context state so an older turn can never overwrite newer slots.
     */
    @Transactional
    public long nextTurnSeq(String conversationId) {
        if (conversationRepository.incrementTurnSeq(conversationId) <= 0) {
            throw BusinessException.notFound("会话不存在: " + conversationId);
        }
        return conversationRepository.findTurnSeqById(conversationId);
    }

    @Transactional
    public void touch(String conversationId, String title) {
        conversationRepository.findByIdForUpdate(conversationId).ifPresent(conversation -> {
            if (!StringUtils.hasText(conversation.getTitle()) && StringUtils.hasText(title)) {
                conversation.setTitle(truncate(title, 100));
            }
            conversation.setLastMessageAt(Instant.now());
        });
    }

    public Conversation get(String conversationId) {
        return conversationRepository.findById(conversationId)
                .orElseThrow(() -> BusinessException.notFound("会话不存在: " + conversationId));
    }

    private Conversation createWithRetry(String id, String customerNo) {
        TransactionTemplate requiresNew = new TransactionTemplate(transactionManager);
        requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        try {
            Conversation created = requiresNew.execute(status -> {
                Conversation conversation = new Conversation();
                conversation.setId(id);
                conversation.setCustomerNo(customerNo);
                conversation.setStatus(ConversationStatus.ACTIVE);
                conversation.setLastMessageAt(Instant.now());
                return conversationRepository.saveAndFlush(conversation);
            });
            if (created == null) {
                throw new IllegalStateException("Failed to create conversation: " + id);
            }
            return created;
        } catch (DataIntegrityViolationException ex) {
            Conversation existing = conversationRepository.findById(id)
                    .orElseThrow(() -> ex);
            requireOwned(existing, customerNo);
            return existing;
        }
    }

    private void validateConversationId(String conversationId) {
        if (conversationId.length() > 64) {
            throw BusinessException.badRequest("conversationId 长度不能超过 64");
        }
        if (!CONVERSATION_ID.matcher(conversationId).matches()) {
            throw BusinessException.badRequest("conversationId 格式不合法");
        }
    }

    private void requireOwned(Conversation conversation, String customerNo) {
        if (!conversation.getCustomerNo().equals(customerNo)) {
            throw BusinessException.notFound("会话不存在: " + conversation.getId());
        }
    }

    private String truncate(String text, int maxLength) {
        return text.length() <= maxLength ? text : text.substring(0, maxLength);
    }
}
