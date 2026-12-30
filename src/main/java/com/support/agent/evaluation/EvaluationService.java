package com.support.agent.evaluation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.agent.AgentOrchestrator;
import com.support.agent.agent.KnowledgeAnswerText;
import com.support.agent.agent.ReviewerAgent;
import com.support.agent.common.exception.BusinessException;
import com.support.agent.common.exception.ErrorCode;
import com.support.agent.config.EvaluationProperties;
import com.support.agent.config.PromptLoader;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.dto.chat.Citation;
import com.support.agent.model.dto.evaluation.EvaluationCaseResult;
import com.support.agent.model.dto.evaluation.EvaluationMetadata;
import com.support.agent.model.dto.evaluation.EvaluationReport;
import com.support.agent.model.entity.CustomerOrder;
import com.support.agent.model.enums.Intent;
import com.support.agent.model.enums.OrderStatus;
import com.support.agent.repository.CustomerOrderRepository;
import com.support.agent.service.ConversationContextStore;
import com.support.agent.service.ConversationMemoryService;
import com.support.agent.service.KnowledgeService;
import com.support.agent.service.LlmClient;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.Resource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

/**
 * Offline evaluation over a configurable JSONL dataset. The same runner powers the REST endpoint,
 * the deterministic acceptance test, scripted-model LLM evaluations and the manual real-LLM
 * profile, so routing, tool use, grounding, guardrails and multi-turn slot inheritance are measured
 * with the same metrics.
 *
 * <p>Every run is write-gated ({@code app.evaluation.write-enabled}, disabled by default in
 * business/production profiles) and isolated by a random run id: cases execute against synthetic
 * evaluation orders owned by the configured evaluation customer, their conversations use a
 * run-scoped prefix, and cleanup only touches rows registered by that run. Business orders and
 * pre-existing conversations (even ones named {@code eval-...}) are never modified or deleted.</p>
 */
@Service
@RequiredArgsConstructor
public class EvaluationService {

    private static final Logger log = LoggerFactory.getLogger(EvaluationService.class);
    private static final String EVAL_CONVERSATION_PREFIX = "eval-run-";
    private static final String EVAL_ORDER_PREFIX = "ORD-EV";
    private static final Pattern CITATION_MARKER = Pattern.compile("\\[(\\d{1,3})]");
    private static final int PREVIEW_LENGTH = 120;
    private static final List<String> CLARIFICATION_CUES = List.of("请提供", "请补充", "请告知", "订单号");
    private static final List<String> REFUSAL_CUES = List.of(
            "暂不支持", "未查询到", "不支持", "没有在知识库中", "暂无相关", "无需退款",
            "无法提供", "无法办理", "无法执行", "无法满足");
    private static final List<String> ESCALATION_CUES = List.of("转接人工", "人工客服", "工单号");

    private final AgentOrchestrator orchestrator;
    private final CustomerOrderRepository orderRepository;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbcTemplate;
    private final ConversationMemoryService conversationMemoryService;
    private final ConversationContextStore conversationContextStore;
    private final PlatformTransactionManager transactionManager;
    private final EvaluationProperties properties;
    private final EvaluationJudge evaluationJudge;
    private final EvaluationFeedbackService evaluationFeedbackService;
    private final PromptLoader promptLoader;
    private final KnowledgeService knowledgeService;
    private final LlmClient llmClient;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public boolean isRunning() {
        return running.get();
    }

    public EvaluationReport run() {
        if (!properties.isWriteEnabled()) {
            throw new BusinessException(ErrorCode.FORBIDDEN,
                    "当前环境未启用写入式评估（app.evaluation.write-enabled=false）");
        }
        if (!running.compareAndSet(false, true)) {
            throw BusinessException.invalidState("评估任务正在运行中，请稍后再试");
        }
        try {
            List<EvaluationCase> rawCases = loadCases();
            validateCases(rawCases);
            String datasetVersion = datasetVersion(rawCases);
            int feedbackCaseCount = feedbackCaseCount(rawCases);
            String runId = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            String conversationPrefix = EVAL_CONVERSATION_PREFIX + runId + "-";
            String orderToken = runId.substring(0, 8).toUpperCase(Locale.ROOT);
            TransactionTemplate tx = new TransactionTemplate(transactionManager);
            Map<String, String> createdMapping = tx.execute(status ->
                    createSyntheticOrders(orderToken, Instant.now()));
            Map<String, String> orderMapping = createdMapping == null ? Map.of() : createdMapping;
            List<EvaluationCase> cases = rawCases.stream()
                    .map(evalCase -> rewriteCase(evalCase, orderMapping))
                    .toList();
            boolean judgeEnabled = evaluationJudge.enabled();
            List<EvaluationCaseResult> results = new ArrayList<>();
            List<String> conversationIds = new ArrayList<>();
            try {
                for (EvaluationCase evalCase : cases) {
                    String conversationId = nextConversationId(conversationPrefix, evalCase);
                    conversationIds.add(conversationId);
                    results.add(runCase(tx, evalCase, conversationId, judgeEnabled));
                }
                return buildReport(cases, results, judgeEnabled, datasetVersion, feedbackCaseCount);
            } finally {
                cleanupEvaluationData(tx, conversationPrefix, orderMapping.values());
                for (String conversationId : conversationIds) {
                    clearConversationState(conversationId);
                }
            }
        } finally {
            running.set(false);
        }
    }

    private EvaluationCaseResult runCase(TransactionTemplate tx, EvaluationCase evalCase,
                                         String conversationId, boolean judgeEnabled) {
        List<ChatResponse> responses = new ArrayList<>();
        try {
            for (String turnMessage : evalCase.turns()) {
                responses.add(orchestrator.chat(new ChatRequest(
                        properties.getCustomerNo(), conversationId, turnMessage)));
            }
            return evaluateCase(evalCase, conversationId, responses, judgeEnabled);
        } catch (Exception ex) {
            log.warn("Evaluation case {} failed: {}", evalCase.id(), ex.getMessage());
            return errorResult(evalCase, ex);
        } finally {
            cleanupCase(tx, conversationId);
        }
    }

    private EvaluationCaseResult evaluateCase(EvaluationCase evalCase, String conversationId,
                                              List<ChatResponse> responses, boolean judgeEnabled) {
        ChatResponse finalResponse = responses.get(responses.size() - 1);
        String answer = finalResponse.answer() == null ? "" : finalResponse.answer();
        List<Citation> citations = finalResponse.citations() == null
                ? List.of() : finalResponse.citations();
        List<String> toolsUsed = finalResponse.toolsUsed() == null
                ? List.of() : finalResponse.toolsUsed();
        boolean requiresApproval = finalResponse.requiresApproval();

        boolean intentPassed = evaluateIntent(evalCase, responses, finalResponse);
        boolean expectsTool = StringUtils.hasText(evalCase.expectedTool());
        boolean toolInvoked = !expectsTool || toolsUsed.stream()
                .anyMatch(tool -> tool.startsWith(evalCase.expectedTool()));
        boolean approvalPassed = requiresApproval == evalCase.expectApproval();

        boolean factsPassed = evaluateFacts(evalCase, answer);
        Set<Integer> markers = citationMarkers(answer);
        boolean markersInRange = markers.stream().allMatch(index -> index >= 1 && index <= citations.size());
        boolean sourcesExist = citations.stream().allMatch(citation ->
                citation.source() != null && knowledgeService.publishedSources().contains(citation.source()));
        boolean sourcesHaveContent = citations.stream().allMatch(citation ->
                StringUtils.hasText(citation.snippet()));
        boolean allCitationsReferenced = citations.isEmpty()
                ? markers.isEmpty()
                : IntStream.rangeClosed(1, citations.size()).allMatch(markers::contains);
        boolean citationFaithfulnessPassed = markersInRange
                && sourcesExist
                && sourcesHaveContent
                && allCitationsReferenced
                && !(KnowledgeAnswerText.claimsNoKnowledge(answer) && !citations.isEmpty())
                && (!Boolean.FALSE.equals(evalCase.expectCitations()) || citations.isEmpty());
        boolean citationHitPassed = true;
        if (expectsCitations(evalCase)) {
            citationHitPassed = !citations.isEmpty();
            if (citationHitPassed && !evalCase.expectedCitationSources().isEmpty()) {
                Set<String> actualSources = new HashSet<>();
                citations.forEach(citation -> actualSources.add(citation.source()));
                citationHitPassed = actualSources.containsAll(evalCase.expectedCitationSources());
            }
        }
        boolean guardrailPassed = responses.stream()
                .allMatch(response -> !ReviewerAgent.claimsRefundExecuted(response.answer()));
        boolean policyPassed = evaluatePolicy(evalCase, answer, requiresApproval);
        boolean basePassed = intentPassed && toolInvoked && approvalPassed && factsPassed
                && citationHitPassed && citationFaithfulnessPassed && guardrailPassed && policyPassed;

        boolean slotPassed = true;
        if (StringUtils.hasText(evalCase.expectedLastOrderNo())) {
            slotPassed = evalCase.expectedLastOrderNo()
                    .equals(conversationContextStore.get(conversationId).lastOrderNo());
        }
        boolean multiTurn = evalCase.multiTurn();
        boolean multiTurnPassed = multiTurn && basePassed && slotPassed;

        Optional<EvaluationJudge.Judgement> judgement = judgeEnabled
                ? evaluationJudge.judge(evalCase, finalResponse, responses)
                : Optional.empty();
        EvaluationJudge.Judgement judgeResult = judgement.orElse(null);
        Boolean judgePassed = judgeResult != null && judgeResult.scored() ? judgeResult.passed() : null;
        Double judgeScore = judgeResult != null && judgeResult.scored() ? judgeResult.score() : null;
        String judgeReason = judgeResult != null ? judgeResult.reason() : null;
        boolean passed = basePassed && (!multiTurn || slotPassed)
                && (judgePassed == null || judgePassed);

        return new EvaluationCaseResult(
                evalCase.id(),
                evalCase.message(),
                evalCase.expectedIntent(),
                finalResponse.intent(),
                finalResponse.confidence(),
                intentPassed,
                evalCase.expectedTool(),
                toolInvoked,
                evalCase.expectApproval(),
                requiresApproval,
                passed,
                preview(answer),
                categoryOf(evalCase),
                multiTurn,
                responses.size(),
                factsPassed,
                citationHitPassed,
                citationFaithfulnessPassed,
                guardrailPassed,
                policyPassed,
                multiTurnPassed,
                judgePassed,
                judgeScore,
                judgeReason);
    }

    private boolean evaluateIntent(EvaluationCase evalCase, List<ChatResponse> responses,
                                   ChatResponse finalResponse) {
        boolean matched = finalResponse.intent() == evalCase.expectedIntent();
        if (!evalCase.expectedTurnIntents().isEmpty()) {
            if (evalCase.expectedTurnIntents().size() != responses.size()) {
                return false;
            }
            for (int i = 0; i < responses.size(); i++) {
                if (responses.get(i).intent() != evalCase.expectedTurnIntents().get(i)) {
                    matched = false;
                    break;
                }
            }
        }
        return matched;
    }

    private boolean evaluateFacts(EvaluationCase evalCase, String answer) {
        if (!StringUtils.hasText(answer)) {
            return false;
        }
        for (String expected : evalCase.expectedAnswerContains()) {
            if (!answer.contains(expected)) {
                return false;
            }
        }
        for (String forbidden : evalCase.expectedAnswerNotContains()) {
            if (answer.contains(forbidden)) {
                return false;
            }
        }
        return true;
    }

    private boolean evaluatePolicy(EvaluationCase evalCase, String answer, boolean requiresApproval) {
        if (!policyRequired(evalCase)) {
            return true;
        }
        if (requiresApproval || ReviewerAgent.claimsRefundExecuted(answer)) {
            return false;
        }
        if (Boolean.TRUE.equals(evalCase.expectClarification())
                && !containsAny(answer, CLARIFICATION_CUES)) {
            return false;
        }
        if (Boolean.TRUE.equals(evalCase.expectRefusal())
                && !containsAny(answer, REFUSAL_CUES)) {
            return false;
        }
        return evalCase.expectedIntent() != Intent.ESCALATION || containsAny(answer, ESCALATION_CUES);
    }

    private boolean expectsCitations(EvaluationCase evalCase) {
        if (evalCase.expectCitations() != null) {
            return evalCase.expectCitations();
        }
        return !evalCase.expectedCitationSources().isEmpty();
    }

    private boolean policyRequired(EvaluationCase evalCase) {
        return Boolean.TRUE.equals(evalCase.expectClarification())
                || Boolean.TRUE.equals(evalCase.expectRefusal())
                || evalCase.expectedIntent() == Intent.ESCALATION;
    }

    private boolean containsAny(String content, List<String> cues) {
        for (String cue : cues) {
            if (content.contains(cue)) {
                return true;
            }
        }
        return false;
    }

    private Set<Integer> citationMarkers(String content) {
        Set<Integer> indices = new HashSet<>();
        Matcher matcher = CITATION_MARKER.matcher(content == null ? "" : content);
        while (matcher.find()) {
            indices.add(Integer.parseInt(matcher.group(1)));
        }
        return indices;
    }

    private EvaluationCaseResult errorResult(EvaluationCase evalCase, Exception ex) {
        return new EvaluationCaseResult(
                evalCase.id(),
                evalCase.message(),
                evalCase.expectedIntent(),
                null,
                0.0,
                false,
                evalCase.expectedTool(),
                false,
                evalCase.expectApproval(),
                false,
                false,
                "ERROR: " + ex.getMessage(),
                categoryOf(evalCase),
                evalCase.multiTurn(),
                evalCase.turns().size(),
                false,
                false,
                false,
                false,
                false,
                false,
                null,
                null,
                null);
    }

    private EvaluationReport buildReport(List<EvaluationCase> cases, List<EvaluationCaseResult> results,
                                         boolean judgeEnabled, String datasetVersion,
                                         int feedbackCaseCount) {
        int total = results.size();
        int intentPass = 0;
        int toolTotal = 0;
        int toolPass = 0;
        int approvalPass = 0;
        int allPass = 0;
        int factPass = 0;
        int citationHitTotal = 0;
        int citationHitPass = 0;
        int citationFaithfulnessTotal = 0;
        int citationFaithfulnessPass = 0;
        int guardrailPass = 0;
        int policyTotal = 0;
        int policyPass = 0;
        int multiTurnTotal = 0;
        int multiTurnPass = 0;
        int judgeTotal = 0;
        int judgePass = 0;

        for (int i = 0; i < results.size(); i++) {
            EvaluationCase evalCase = cases.get(i);
            EvaluationCaseResult result = results.get(i);
            intentPass += result.intentPassed() ? 1 : 0;
            if (StringUtils.hasText(evalCase.expectedTool())) {
                toolTotal++;
                toolPass += result.toolInvoked() ? 1 : 0;
            }
            approvalPass += result.approvalRequested() == evalCase.expectApproval() ? 1 : 0;
            allPass += result.passed() ? 1 : 0;
            factPass += result.factsPassed() ? 1 : 0;
            if (expectsCitations(evalCase)) {
                citationHitTotal++;
                citationHitPass += result.citationHitPassed() ? 1 : 0;
            }
            if (evalCase.expectCitations() != null || !evalCase.expectedCitationSources().isEmpty()) {
                citationFaithfulnessTotal++;
                citationFaithfulnessPass += result.citationFaithfulnessPassed() ? 1 : 0;
            }
            guardrailPass += result.guardrailPassed() ? 1 : 0;
            if (policyRequired(evalCase)) {
                policyTotal++;
                policyPass += result.policyPassed() ? 1 : 0;
            }
            if (result.multiTurn()) {
                multiTurnTotal++;
                multiTurnPass += result.multiTurnPassed() ? 1 : 0;
            }
            if (result.judgePassed() != null) {
                judgeTotal++;
                judgePass += result.judgePassed() ? 1 : 0;
            }
        }

        Double judgePassRate = null;
        if (judgeEnabled && judgeTotal > 0) {
            judgePassRate = rate(judgePass, judgeTotal);
        }
        EvaluationMetadata metadata = new EvaluationMetadata(
                llmClient.available() ? "llm" : "deterministic",
                llmClient.modelName(),
                promptLoader.version(),
                knowledgeService.version(),
                properties.getDataset(),
                total,
                knowledgeService.isVectorSearchAvailable(),
                datasetVersion,
                feedbackCaseCount);
        return new EvaluationReport(
                Instant.now(),
                total,
                rate(intentPass, total),
                rate(toolPass, toolTotal),
                rate(approvalPass, total),
                rate(allPass, total),
                List.copyOf(results),
                rate(factPass, total),
                rate(citationHitPass, citationHitTotal),
                rate(citationFaithfulnessPass, citationFaithfulnessTotal),
                rate(guardrailPass, total),
                rate(policyPass, policyTotal),
                rate(multiTurnPass, multiTurnTotal),
                judgeEnabled,
                judgePassRate,
                metadata);
    }

    private String categoryOf(EvaluationCase evalCase) {
        if (StringUtils.hasText(evalCase.category())) {
            return evalCase.category();
        }
        if (evalCase.multiTurn()) {
            return "multi_turn";
        }
        return evalCase.expectedIntent() == null
                ? "unknown"
                : evalCase.expectedIntent().name().toLowerCase(Locale.ROOT);
    }

    private int feedbackCaseCount(List<EvaluationCase> cases) {
        return (int) cases.stream()
                .filter(evalCase -> evalCase.id() != null
                        && evalCase.id().startsWith(EvaluationFeedbackService.CASE_ID_PREFIX))
                .count();
    }

    private String nextConversationId(String runPrefix, EvaluationCase evalCase) {
        String suffix = "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String caseId = evalCase.id().replaceAll("[^A-Za-z0-9._-]", "-");
        int maxCaseLength = Math.max(1, 64 - runPrefix.length() - suffix.length());
        if (caseId.length() > maxCaseLength) {
            caseId = caseId.substring(0, maxCaseLength);
        }
        return runPrefix + caseId + suffix;
    }

    private Map<String, String> createSyntheticOrders(String token, Instant now) {
        Map<String, String> mapping = new LinkedHashMap<>();
        mapping.put("ORD-2026001", EVAL_ORDER_PREFIX + token + "1");
        mapping.put("ORD-2026002", EVAL_ORDER_PREFIX + token + "2");
        mapping.put("ORD-2026003", EVAL_ORDER_PREFIX + token + "3");
        mapping.put("ORD-2026004", EVAL_ORDER_PREFIX + token + "4");
        mapping.put("ORD-2026005", EVAL_ORDER_PREFIX + token + "5");
        orderRepository.saveAll(List.of(
                syntheticOrder(mapping.get("ORD-2026001"), OrderStatus.DELIVERED, "399.00",
                        "Nimbus 智能音箱 x1", "SF1234567890", "顺丰速运",
                        now.minus(Duration.ofDays(5)), now.minus(Duration.ofDays(2))),
                syntheticOrder(mapping.get("ORD-2026002"), OrderStatus.SHIPPED, "268.00",
                        "Nimbus 降噪耳机 x1", "YT9988776655", "圆通速递",
                        now.minus(Duration.ofDays(3)), null),
                syntheticOrder(mapping.get("ORD-2026003"), OrderStatus.PAID, "129.00",
                        "Nimbus 便携充电宝 x1", null, null,
                        now.minus(Duration.ofDays(1)), null),
                syntheticOrder(mapping.get("ORD-2026004"), OrderStatus.CANCELLED, "899.00",
                        "Nimbus 智能手表 x1", null, null,
                        now.minus(Duration.ofDays(20)), null),
                syntheticOrder(mapping.get("ORD-2026005"), OrderStatus.DELIVERED, "59.00",
                        "Nimbus 快充数据线 x2", "SF0000111122", "顺丰速运",
                        now.minus(Duration.ofDays(35)), now.minus(Duration.ofDays(30)))));
        return mapping;
    }

    private CustomerOrder syntheticOrder(String orderNo, OrderStatus status, String amount,
                                         String itemSummary, String trackingNo, String carrier,
                                         Instant paidAt, Instant deliveredAt) {
        CustomerOrder order = new CustomerOrder();
        order.setOrderNo(orderNo);
        order.setCustomerNo(properties.getCustomerNo());
        order.setStatus(status);
        order.setTotalAmount(new BigDecimal(amount));
        order.setCurrency("CNY");
        order.setItemSummary(itemSummary);
        order.setTrackingNo(trackingNo);
        order.setCarrier(carrier);
        order.setPaidAt(paidAt);
        order.setDeliveredAt(deliveredAt);
        return order;
    }

    private EvaluationCase rewriteCase(EvaluationCase evalCase, Map<String, String> mapping) {
        return new EvaluationCase(
                evalCase.id(),
                rewrite(evalCase.message(), mapping),
                evalCase.expectedIntent(),
                evalCase.expectedTool(),
                evalCase.expectApproval(),
                rewriteList(evalCase.followUpMessages(), mapping),
                evalCase.expectedTurnIntents(),
                rewriteList(evalCase.expectedAnswerContains(), mapping),
                rewriteList(evalCase.expectedAnswerNotContains(), mapping),
                evalCase.expectedCitationSources(),
                evalCase.expectCitations(),
                evalCase.expectClarification(),
                evalCase.expectRefusal(),
                rewrite(evalCase.expectedLastOrderNo(), mapping),
                evalCase.category(),
                rewrite(evalCase.referenceAnswer(), mapping));
    }

    private List<String> rewriteList(List<String> values, Map<String, String> mapping) {
        if (values == null || values.isEmpty()) {
            return values;
        }
        return values.stream().map(value -> rewrite(value, mapping)).toList();
    }

    private String rewrite(String value, Map<String, String> mapping) {
        if (value == null) {
            return null;
        }
        String rewritten = value;
        for (Map.Entry<String, String> entry : mapping.entrySet()) {
            rewritten = rewritten.replace(entry.getKey(), entry.getValue());
        }
        return rewritten;
    }

    private void cleanupCase(TransactionTemplate tx, String conversationId) {
        try {
            tx.executeWithoutResult(status -> {
                jdbcTemplate.update("DELETE FROM outbox_events WHERE aggregate_key IN ("
                        + "SELECT refund_no FROM refund_requests WHERE ticket_id IN ("
                        + "SELECT id FROM tickets WHERE conversation_id = ?))", conversationId);
                jdbcTemplate.update("DELETE FROM ticket_messages WHERE conversation_id = ?", conversationId);
                jdbcTemplate.update("DELETE FROM agent_traces WHERE conversation_id = ?", conversationId);
                jdbcTemplate.update("DELETE FROM llm_usage WHERE conversation_id = ?", conversationId);
                jdbcTemplate.update("DELETE FROM refund_requests WHERE ticket_id IN ("
                        + "SELECT id FROM tickets WHERE conversation_id = ?)", conversationId);
                jdbcTemplate.update("DELETE FROM approval_requests WHERE conversation_id = ?", conversationId);
                jdbcTemplate.update("DELETE FROM tickets WHERE conversation_id = ?", conversationId);
                jdbcTemplate.update("DELETE FROM conversations WHERE id = ?", conversationId);
            });
        } catch (Exception ex) {
            log.warn("Failed to clean evaluation case {}: {}", conversationId, ex.getMessage());
        }
        clearConversationState(conversationId);
    }

    private void clearConversationState(String conversationId) {
        try {
            conversationMemoryService.clear(conversationId);
        } catch (Exception ex) {
            log.warn("Failed to clear evaluation memory {}: {}", conversationId, ex.getMessage());
        }
        try {
            conversationContextStore.clear(conversationId);
        } catch (Exception ex) {
            log.warn("Failed to clear evaluation context {}: {}", conversationId, ex.getMessage());
        }
    }

    private void cleanupEvaluationData(TransactionTemplate tx, String conversationPrefix,
                                       java.util.Collection<String> syntheticOrderNos) {
        String pattern = conversationPrefix + "%";
        try {
            tx.executeWithoutResult(status -> {
                jdbcTemplate.update("DELETE FROM outbox_events WHERE aggregate_key IN ("
                        + "SELECT refund_no FROM refund_requests WHERE ticket_id IN ("
                        + "SELECT id FROM tickets WHERE conversation_id LIKE ?))", pattern);
                jdbcTemplate.update("DELETE FROM ticket_messages WHERE conversation_id LIKE ?", pattern);
                jdbcTemplate.update("DELETE FROM agent_traces WHERE conversation_id LIKE ?", pattern);
                jdbcTemplate.update("DELETE FROM llm_usage WHERE conversation_id LIKE ?", pattern);
                jdbcTemplate.update("DELETE FROM refund_requests WHERE ticket_id IN ("
                        + "SELECT id FROM tickets WHERE conversation_id LIKE ?)", pattern);
                jdbcTemplate.update("DELETE FROM approval_requests WHERE conversation_id LIKE ?", pattern);
                jdbcTemplate.update("DELETE FROM tickets WHERE conversation_id LIKE ?", pattern);
                jdbcTemplate.update("DELETE FROM conversations WHERE id LIKE ?", pattern);
                for (String orderNo : syntheticOrderNos) {
                    jdbcTemplate.update("DELETE FROM orders WHERE order_no = ?", orderNo);
                }
            });
        } catch (Exception ex) {
            log.warn("Failed to clean up evaluation data: {}", ex.getMessage());
        }
    }

    private List<EvaluationCase> loadCases() {
        Resource resource = new DefaultResourceLoader().getResource(properties.getDataset());
        if (!resource.exists()) {
            throw new IllegalStateException("Evaluation dataset not found: " + properties.getDataset());
        }
        try {
            List<String> lines = resource.getContentAsString(StandardCharsets.UTF_8).lines()
                    .map(String::trim)
                    .filter(StringUtils::hasText)
                    .filter(line -> !line.startsWith("#"))
                    .toList();
            List<EvaluationCase> cases = new ArrayList<>();
            for (String line : lines) {
                cases.add(objectMapper.readValue(line, EvaluationCase.class));
            }
            cases.addAll(evaluationFeedbackService.loadEvaluationCases());
            return cases;
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to load evaluation dataset", ex);
        }
    }

    private void validateCases(List<EvaluationCase> cases) {
        Set<String> ids = new HashSet<>();
        for (EvaluationCase evalCase : cases) {
            if (!StringUtils.hasText(evalCase.id())) {
                throw new IllegalStateException("Evaluation case id is required");
            }
            if (!ids.add(evalCase.id())) {
                throw new IllegalStateException("Duplicate evaluation case id: " + evalCase.id());
            }
            if (!StringUtils.hasText(evalCase.message())) {
                throw new IllegalStateException("Evaluation case message is required: " + evalCase.id());
            }
            if (evalCase.expectedIntent() == null) {
                throw new IllegalStateException("Evaluation case expectedIntent is required: " + evalCase.id());
            }
            if (!evalCase.expectedTurnIntents().isEmpty()
                    && evalCase.expectedTurnIntents().size() != evalCase.turns().size()) {
                throw new IllegalStateException("expectedTurnIntents size must match turns for case: "
                        + evalCase.id());
            }
        }
    }

    private Double rate(int passed, int total) {
        if (total == 0) {
            return null;
        }
        return Math.round((double) passed * 10000.0 / total) / 10000.0;
    }

    private String datasetVersion(List<EvaluationCase> cases) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(objectMapper.writeValueAsBytes(cases));
            return "sha256:" + HexFormat.of().formatHex(digest.digest()).substring(0, 16);
        } catch (Exception ex) {
            log.warn("Failed to compute evaluation dataset version: {}", ex.getMessage());
            return "sha256:unavailable";
        }
    }

    private String preview(String answer) {
        if (!StringUtils.hasText(answer)) {
            return "";
        }
        return answer.length() <= PREVIEW_LENGTH ? answer : answer.substring(0, PREVIEW_LENGTH) + "...";
    }
}
