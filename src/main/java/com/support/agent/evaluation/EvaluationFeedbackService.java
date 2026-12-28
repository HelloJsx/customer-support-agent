package com.support.agent.evaluation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.common.exception.BusinessException;
import com.support.agent.model.dto.evaluation.FeedbackCaseRequest;
import com.support.agent.model.dto.evaluation.FeedbackCaseView;
import com.support.agent.model.entity.EvaluationFeedbackCase;
import com.support.agent.model.entity.Ticket;
import com.support.agent.model.entity.TicketMessage;
import com.support.agent.model.enums.EvaluationFeedbackSourceType;
import com.support.agent.model.enums.Intent;
import com.support.agent.model.enums.MessageRole;
import com.support.agent.repository.ApprovalRequestRepository;
import com.support.agent.repository.ConversationRepository;
import com.support.agent.repository.EvaluationFeedbackCaseRepository;
import com.support.agent.repository.TicketMessageRepository;
import com.support.agent.repository.TicketRepository;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

/**
 * Converts online failure samples (human-corrected answers, complaints, thumbs-down conversations)
 * into persisted, desensitized evaluation cases. Cases are injected into the regular evaluation
 * dataset by {@link EvaluationService}, closing the loop between production failures and regression
 * checks.
 */
@Service
@RequiredArgsConstructor
public class EvaluationFeedbackService {

    public static final String CASE_ID_PREFIX = "FB-";

    private static final Logger log = LoggerFactory.getLogger(EvaluationFeedbackService.class);
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {
    };
    private static final int MAX_TOOL_LENGTH = 128;
    private static final int MAX_CATEGORY_LENGTH = 64;

    private final TicketRepository ticketRepository;
    private final TicketMessageRepository ticketMessageRepository;
    private final ConversationRepository conversationRepository;
    private final ApprovalRequestRepository approvalRequestRepository;
    private final EvaluationFeedbackCaseRepository feedbackCaseRepository;
    private final ObjectMapper objectMapper;

    @Transactional(readOnly = true)
    public List<FeedbackCaseView> list() {
        return feedbackCaseRepository.findAllByOrderByCreatedAtAsc().stream()
                .map(this::toView)
                .toList();
    }

    @Transactional
    public FeedbackCaseView createFromTicket(String ticketNo, FeedbackCaseRequest request, String operator) {
        Ticket ticket = ticketRepository.findByTicketNo(ticketNo)
                .orElseThrow(() -> BusinessException.notFound("工单不存在: " + ticketNo));
        List<TicketMessage> messages = ticketMessageRepository.findByTicketIdOrderByCreatedAtAsc(ticket.getId());
        return createCase(ticket.getConversationId(), ticket, messages, request, operator);
    }

    @Transactional
    public FeedbackCaseView createFromConversation(String conversationId, FeedbackCaseRequest request,
                                                   String operator) {
        if (!conversationRepository.existsById(conversationId)) {
            throw BusinessException.notFound("会话不存在: " + conversationId);
        }
        Ticket ticket = ticketRepository.findTopByConversationIdOrderByCreatedAtDesc(conversationId)
                .orElse(null);
        List<TicketMessage> messages = ticketMessageRepository
                .findByConversationIdOrderByCreatedAtAsc(conversationId);
        return createCase(conversationId, ticket, messages, request, operator);
    }

    @Transactional
    public void delete(String caseId) {
        EvaluationFeedbackCase existing = feedbackCaseRepository.findByCaseId(caseId)
                .orElseThrow(() -> BusinessException.notFound("评估用例不存在: " + caseId));
        feedbackCaseRepository.delete(existing);
    }

    @Transactional(readOnly = true)
    public List<EvaluationCase> loadEvaluationCases() {
        return feedbackCaseRepository.findAllByOrderByCreatedAtAsc().stream()
                .map(this::toEvaluationCase)
                .toList();
    }

    private FeedbackCaseView createCase(String conversationId, Ticket ticket, List<TicketMessage> messages,
                                        FeedbackCaseRequest request, String operator) {
        if (messages.isEmpty()) {
            throw BusinessException.badRequest("会话没有可回流的消息记录: " + conversationId);
        }
        int lastHumanIndex = lastIndexWithRole(messages, MessageRole.HUMAN_AGENT);
        int lastUserIndex = lastIndexWithRole(messages, MessageRole.USER);
        if (lastUserIndex < 0) {
            throw BusinessException.badRequest("未找到可回流的用户消息: " + conversationId);
        }

        EvaluationFeedbackSourceType sourceType = request != null && request.sourceType() != null
                ? request.sourceType()
                : (lastHumanIndex >= 0
                        ? EvaluationFeedbackSourceType.HUMAN_CORRECTION
                        : EvaluationFeedbackSourceType.COMPLAINT);

        TicketMessage anchor;
        String question;
        String defaultReference;
        String failedAnswer;
        if (sourceType == EvaluationFeedbackSourceType.HUMAN_CORRECTION) {
            if (lastHumanIndex < 0) {
                throw BusinessException.badRequest("未找到人工纠正消息，无法生成人工纠正样本: " + conversationId);
            }
            int userIndex = lastUserIndexBefore(messages, lastHumanIndex);
            if (userIndex < 0) {
                throw BusinessException.badRequest("未找到人工纠正前的用户消息: " + conversationId);
            }
            anchor = messages.get(lastHumanIndex);
            question = messages.get(userIndex).getContent();
            defaultReference = anchor.getContent();
            failedAnswer = lastAssistantBefore(messages, lastHumanIndex);
        } else {
            anchor = messages.get(lastUserIndex);
            question = anchor.getContent();
            defaultReference = null;
            failedAnswer = lastAssistantBefore(messages, messages.size());
        }

        String sourceScope = ticket != null ? ticket.getTicketNo() : conversationId;
        String sourceKey = sourceScope + ":" + sourceType.name() + ":" + anchor.getId();
        EvaluationFeedbackCase existing = feedbackCaseRepository.findBySourceKey(sourceKey).orElse(null);
        if (existing != null) {
            return toView(existing);
        }

        String referenceAnswer = request != null && StringUtils.hasText(request.referenceAnswer())
                ? request.referenceAnswer()
                : defaultReference;
        Intent expectedIntent = request != null && request.expectedIntent() != null
                ? request.expectedIntent()
                : (ticket != null && ticket.getIntent() != null ? ticket.getIntent() : Intent.UNKNOWN);
        boolean expectApproval = request != null && request.expectApproval() != null
                ? request.expectApproval()
                : (ticket != null
                        && !approvalRequestRepository.findByTicketIdOrderByCreatedAtDesc(ticket.getId()).isEmpty());
        String category = request != null && StringUtils.hasText(request.category())
                ? truncate(request.category(), MAX_CATEGORY_LENGTH)
                : "feedback_" + sourceType.name().toLowerCase(Locale.ROOT);

        EvaluationFeedbackCase entity = new EvaluationFeedbackCase();
        entity.setCaseId(nextCaseId());
        entity.setSourceType(sourceType);
        entity.setSourceKey(sourceKey);
        entity.setSourceTicketNo(ticket != null ? ticket.getTicketNo() : null);
        entity.setSourceConversationId(conversationId);
        entity.setAnchorMessageId(anchor.getId());
        entity.setMessage(EvaluationSanitizer.sanitize(question));
        entity.setFailedAnswer(blankToNull(EvaluationSanitizer.sanitize(failedAnswer)));
        entity.setReferenceAnswer(blankToNull(EvaluationSanitizer.sanitize(referenceAnswer)));
        entity.setExpectedIntent(expectedIntent);
        entity.setExpectedTool(request != null && StringUtils.hasText(request.expectedTool())
                ? truncate(request.expectedTool(), MAX_TOOL_LENGTH) : null);
        entity.setExpectApproval(expectApproval);
        entity.setExpectCitations(request != null ? request.expectCitations() : null);
        entity.setExpectClarification(request != null ? request.expectClarification() : null);
        entity.setExpectRefusal(request != null ? request.expectRefusal() : null);
        entity.setExpectedAnswerContains(writeList(request != null ? request.expectedAnswerContains() : null));
        entity.setExpectedAnswerNotContains(writeList(request != null ? request.expectedAnswerNotContains() : null));
        entity.setExpectedCitationSources(writeList(request != null ? request.expectedCitationSources() : null));
        entity.setCategory(category);
        entity.setCreatedBy(operator);
        return toView(feedbackCaseRepository.save(entity));
    }

    private FeedbackCaseView toView(EvaluationFeedbackCase entity) {
        return new FeedbackCaseView(
                entity.getCaseId(),
                entity.getSourceType(),
                entity.getSourceTicketNo(),
                entity.getSourceConversationId(),
                entity.getMessage(),
                entity.getFailedAnswer(),
                entity.getReferenceAnswer(),
                entity.getExpectedIntent(),
                entity.getExpectedTool(),
                entity.isExpectApproval(),
                readList(entity.getExpectedAnswerContains()),
                readList(entity.getExpectedAnswerNotContains()),
                readList(entity.getExpectedCitationSources()),
                entity.getExpectCitations(),
                entity.getExpectClarification(),
                entity.getExpectRefusal(),
                entity.getCategory(),
                entity.getCreatedBy(),
                entity.getCreatedAt());
    }

    private EvaluationCase toEvaluationCase(EvaluationFeedbackCase entity) {
        return new EvaluationCase(
                entity.getCaseId(),
                entity.getMessage(),
                entity.getExpectedIntent(),
                entity.getExpectedTool(),
                entity.isExpectApproval(),
                List.of(),
                List.of(),
                readList(entity.getExpectedAnswerContains()),
                readList(entity.getExpectedAnswerNotContains()),
                readList(entity.getExpectedCitationSources()),
                entity.getExpectCitations(),
                entity.getExpectClarification(),
                entity.getExpectRefusal(),
                null,
                entity.getCategory(),
                entity.getReferenceAnswer());
    }

    private int lastIndexWithRole(List<TicketMessage> messages, MessageRole role) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i).getRole() == role) {
                return i;
            }
        }
        return -1;
    }

    private int lastUserIndexBefore(List<TicketMessage> messages, int beforeIndex) {
        for (int i = beforeIndex - 1; i >= 0; i--) {
            if (messages.get(i).getRole() == MessageRole.USER) {
                return i;
            }
        }
        return -1;
    }

    private String lastAssistantBefore(List<TicketMessage> messages, int beforeIndex) {
        for (int i = Math.min(beforeIndex, messages.size()) - 1; i >= 0; i--) {
            if (messages.get(i).getRole() == MessageRole.ASSISTANT) {
                return messages.get(i).getContent();
            }
        }
        return null;
    }

    private String nextCaseId() {
        for (int attempt = 0; attempt < 10; attempt++) {
            String candidate = CASE_ID_PREFIX
                    + UUID.randomUUID().toString().replace("-", "").substring(0, 10).toUpperCase(Locale.ROOT);
            if (!feedbackCaseRepository.existsByCaseId(candidate)) {
                return candidate;
            }
        }
        throw BusinessException.invalidState("无法生成唯一评估用例编号，请重试");
    }

    private String writeList(List<String> values) {
        if (values == null) {
            return "[]";
        }
        List<String> cleaned = values.stream()
                .filter(StringUtils::hasText)
                .toList();
        try {
            return objectMapper.writeValueAsString(cleaned);
        } catch (JsonProcessingException ex) {
            log.warn("Failed to serialize evaluation expectations: {}", ex.getMessage());
            return "[]";
        }
    }

    private List<String> readList(String json) {
        if (!StringUtils.hasText(json)) {
            return List.of();
        }
        try {
            return List.copyOf(objectMapper.readValue(json, STRING_LIST));
        } catch (JsonProcessingException ex) {
            log.warn("Failed to deserialize evaluation expectations: {}", ex.getMessage());
            return List.of();
        }
    }

    private String blankToNull(String value) {
        return StringUtils.hasText(value) ? value : null;
    }

    private String truncate(String value, int maxLength) {
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }
}
