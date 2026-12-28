package com.support.agent.evaluation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.agent.AgentOrchestrator;
import com.support.agent.agent.KnowledgeAnswerText;
import com.support.agent.agent.ReviewerAgent;
import com.support.agent.config.EvaluationProperties;
import com.support.agent.config.PromptLoader;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.dto.chat.Citation;
import com.support.agent.model.dto.evaluation.EvaluationCaseResult;
import com.support.agent.model.dto.evaluation.EvaluationMetadata;
import com.support.agent.model.dto.evaluation.EvaluationReport;
import com.support.agent.model.entity.CustomerOrder;
import com.support.agent.model.entity.RefundRequest;
import com.support.agent.model.enums.Intent;
import com.support.agent.model.enums.OrderStatus;
import com.support.agent.model.enums.RefundStatus;
import com.support.agent.repository.CustomerOrderRepository;
import com.support.agent.repository.RefundRequestRepository;
import com.support.agent.service.ConversationContextStore;
import com.support.agent.service.ConversationMemoryService;
import com.support.agent.service.KnowledgeService;
import com.support.agent.service.LlmClient;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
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
 * <p>Each case runs in its own orchestrator transactions; evaluation-scoped rows, chat memory and
 * conversation context are cleaned up after every case, seeded orders are restored after the run,
 * and optional LLM-as-judge scoring is only enabled when explicitly configured.</p>
 */
@Service
@RequiredArgsConstructor
public class EvaluationService {

    private static final Logger log = LoggerFactory.getLogger(EvaluationService.class);
    private static final String EVAL_CONVERSATION_PREFIX = "eval-";
    private static final Pattern CITATION_MARKER = Pattern.compile("\\[(\\d{1,3})]");
    private static final int PREVIEW_LENGTH = 120;
    private static final List<String> CLARIFICATION_CUES = List.of("请提供", "请补充", "请告知", "订单号");
    private static final List<String> REFUSAL_CUES = List.of(
            "暂不支持", "未查询到", "不支持", "没有在知识库中", "暂无相关", "无需退款",
            "无法提供", "无法办理", "无法执行", "无法满足");
    private static final List<String> ESCALATION_CUES = List.of("转接人工", "人工客服", "工单号");
    private static final List<String> EVALUATION_ORDERS = List.of(
            "ORD-2026001", "ORD-2026002", "ORD-2026003", "ORD-2026004");
    private static final EnumSet<RefundStatus> OPEN_REFUND_STATUSES = EnumSet.of(
            RefundStatus.PENDING_APPROVAL, RefundStatus.APPROVED, RefundStatus.EXECUTING);

    private final AgentOrchestrator orchestrator;
    private final CustomerOrderRepository orderRepository;
    private final RefundRequestRepository refundRequestRepository;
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

    public EvaluationReport run() {
        List<EvaluationCase> cases = loadCases();
        validateCases(cases);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        EvaluationSnapshot snapshots = tx.execute(status -> prepareEvaluationSnapshot());
        if (snapshots == null) {
            snapshots = EvaluationSnapshot.empty();
        }
        boolean judgeEnabled = evaluationJudge.enabled();
        List<EvaluationCaseResult> results = new ArrayList<>();
        List<String> conversationIds = new ArrayList<>();

        try {
            for (EvaluationCase evalCase : cases) {
                String conversationId = nextConversationId(evalCase);
                conversationIds.add(conversationId);
                results.add(runCase(tx, evalCase, conversationId, judgeEnabled));
            }
            return buildReport(cases, results, judgeEnabled);
        } finally {
            cleanupEvaluationData(tx, snapshots);
            for (String conversationId : conversationIds) {
                clearConversationState(conversationId);
            }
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
                                         boolean judgeEnabled) {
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
        int feedbackCaseCount = (int) cases.stream()
                .filter(evalCase -> evalCase.id() != null
                        && evalCase.id().startsWith(EvaluationFeedbackService.CASE_ID_PREFIX))
                .count();
        EvaluationMetadata metadata = new EvaluationMetadata(
                llmClient.available() ? "llm" : "deterministic",
                llmClient.modelName(),
                promptLoader.version(),
                knowledgeService.version(),
                properties.getDataset(),
                total,
                knowledgeService.isVectorSearchAvailable(),
                datasetVersion(cases),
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

    private String nextConversationId(EvaluationCase evalCase) {
        String suffix = "-" + UUID.randomUUID();
        String prefix = EVAL_CONVERSATION_PREFIX + evalCase.id();
        int maxPrefixLength = 64 - suffix.length();
        if (prefix.length() > maxPrefixLength) {
            prefix = prefix.substring(0, maxPrefixLength);
        }
        return prefix + suffix;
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

    private EvaluationSnapshot prepareEvaluationSnapshot() {
        List<OrderSnapshot> orders = prepareEvaluationOrders();
        List<RefundSnapshot> refunds = new ArrayList<>();
        // Temporarily close pre-existing open refunds on the evaluation orders so cases always
        // exercise a clean draft-creation path even when demo data already has open approvals.
        for (RefundRequest refund : refundRequestRepository.findByOrderNoInAndStatusIn(
                EVALUATION_ORDERS, OPEN_REFUND_STATUSES)) {
            refunds.add(new RefundSnapshot(refund.getId(), refund.getStatus()));
            refund.setStatus(RefundStatus.FAILED);
            refundRequestRepository.save(refund);
        }
        return new EvaluationSnapshot(List.copyOf(orders), List.copyOf(refunds));
    }

    private List<OrderSnapshot> prepareEvaluationOrders() {
        Instant now = Instant.now();
        List<OrderSnapshot> snapshots = new ArrayList<>();
        snapshotAndUpdate(snapshots, "ORD-2026001", order -> {
            order.setStatus(OrderStatus.DELIVERED);
            order.setPaidAt(now.minus(Duration.ofDays(5)));
            order.setDeliveredAt(now.minus(Duration.ofDays(2)));
        });
        snapshotAndUpdate(snapshots, "ORD-2026002", order -> {
            order.setStatus(OrderStatus.SHIPPED);
            order.setDeliveredAt(null);
        });
        snapshotAndUpdate(snapshots, "ORD-2026003", order -> {
            order.setStatus(OrderStatus.PAID);
            order.setDeliveredAt(null);
        });
        snapshotAndUpdate(snapshots, "ORD-2026004", order -> {
            order.setStatus(OrderStatus.CANCELLED);
        });
        return snapshots;
    }

    private void snapshotAndUpdate(List<OrderSnapshot> snapshots, String orderNo,
                                   java.util.function.Consumer<CustomerOrder> mutator) {
        orderRepository.findByOrderNo(orderNo).ifPresent(order -> {
            snapshots.add(new OrderSnapshot(
                    order.getOrderNo(), order.getStatus(), order.getPaidAt(), order.getDeliveredAt()));
            mutator.accept(order);
            orderRepository.save(order);
        });
    }

    private void cleanupEvaluationData(TransactionTemplate tx, EvaluationSnapshot snapshots) {
        try {
            tx.executeWithoutResult(status -> {
                jdbcTemplate.update("DELETE FROM outbox_events WHERE aggregate_key IN ("
                        + "SELECT refund_no FROM refund_requests WHERE ticket_id IN ("
                        + "SELECT id FROM tickets WHERE conversation_id LIKE 'eval-%'))");
                jdbcTemplate.update("DELETE FROM ticket_messages WHERE conversation_id LIKE 'eval-%'");
                jdbcTemplate.update("DELETE FROM agent_traces WHERE conversation_id LIKE 'eval-%'");
                jdbcTemplate.update("DELETE FROM llm_usage WHERE conversation_id LIKE 'eval-%'");
                jdbcTemplate.update("DELETE FROM refund_requests WHERE ticket_id IN ("
                        + "SELECT id FROM tickets WHERE conversation_id LIKE 'eval-%')");
                jdbcTemplate.update("DELETE FROM approval_requests WHERE conversation_id LIKE 'eval-%'");
                jdbcTemplate.update("DELETE FROM tickets WHERE conversation_id LIKE 'eval-%'");
                jdbcTemplate.update("DELETE FROM conversations WHERE id LIKE 'eval-%'");
                for (RefundSnapshot snapshot : snapshots.refunds()) {
                    refundRequestRepository.findById(snapshot.id()).ifPresent(refund -> {
                        refund.setStatus(snapshot.status());
                        refundRequestRepository.save(refund);
                    });
                }
                for (OrderSnapshot snapshot : snapshots.orders()) {
                    orderRepository.findByOrderNo(snapshot.orderNo()).ifPresent(order -> {
                        order.setStatus(snapshot.status());
                        order.setPaidAt(snapshot.paidAt());
                        order.setDeliveredAt(snapshot.deliveredAt());
                        orderRepository.save(order);
                    });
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

    private record EvaluationSnapshot(List<OrderSnapshot> orders, List<RefundSnapshot> refunds) {

        private static EvaluationSnapshot empty() {
            return new EvaluationSnapshot(List.of(), List.of());
        }
    }

    private record OrderSnapshot(String orderNo, OrderStatus status, Instant paidAt, Instant deliveredAt) {
    }

    private record RefundSnapshot(java.util.UUID id, RefundStatus status) {
    }
}
