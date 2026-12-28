package com.support.agent.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.config.PromptLoader;
import com.support.agent.model.enums.Intent;
import com.support.agent.service.LlmClient;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Uses the LLM as supervisor when available, otherwise falls back to the deterministic router.
 *
 * <p>Clear, high-confidence single-domain rule decisions short-circuit without an LLM call. Low
 * confidence, mixed-intent and follow-up turns are sent to the supervisor together with a compact
 * slot summary and the most recent conversation turns.</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class HybridIntentClassifier implements IntentClassifier {

    private static final double DIRECT_RULE_CONFIDENCE = 0.9;
    private static final int MAX_HISTORY_MESSAGES = 6;
    private static final Pattern DOMAIN_COUNT = Pattern.compile("(?:escalation|refund|order|knowledge)=(\\d+)");
    private static final Set<Intent> PARALLEL_ALLOWED = EnumSet.of(Intent.ORDER, Intent.KNOWLEDGE);

    private final LlmClient llmClient;
    private final RuleBasedRouter ruleBasedRouter;
    private final PromptLoader promptLoader;
    private final ObjectMapper objectMapper;

    @Override
    public RoutingDecision classify(String message, ConversationContextState state, List<ChatMessage> history) {
        ConversationContextState context = state == null ? ConversationContextState.empty() : state;
        RoutingDecision ruleDecision = ruleBasedRouter.route(message, context);
        if (isDirectRule(ruleDecision)) {
            return ruleDecision;
        }
        if (llmClient.available()) {
            Optional<String> llmOutput = llmClient.complete(
                    "SUPERVISOR", promptLoader.get("supervisor"), supervisorInput(message, context, history));
            if (llmOutput.isPresent()) {
                Optional<RoutingDecision> parsed = parse(llmOutput.get());
                if (parsed.isPresent()) {
                    return parsed.get();
                }
                log.debug("Could not parse supervisor output, falling back to rules: {}", llmOutput.get());
            }
        }
        return ruleDecision;
    }

    private boolean isDirectRule(RoutingDecision decision) {
        if (decision.intent() == Intent.UNKNOWN || decision.confidence() < DIRECT_RULE_CONFIDENCE) {
            return false;
        }
        if (!decision.parallelIntents().isEmpty()) {
            return false;
        }
        String reason = decision.reason() == null ? "" : decision.reason();
        if (reason.contains("context=")) {
            return false;
        }
        return positiveDomains(reason) <= 1;
    }

    private int positiveDomains(String reason) {
        Matcher matcher = DOMAIN_COUNT.matcher(reason);
        int count = 0;
        while (matcher.find()) {
            if (Integer.parseInt(matcher.group(1)) > 0) {
                count++;
            }
        }
        return count;
    }

    private String supervisorInput(String message, ConversationContextState state, List<ChatMessage> history) {
        StringBuilder input = new StringBuilder();
        input.append("会话槽位：lastOrderNo=").append(orNone(state.lastOrderNo()))
                .append("，lastIntent=").append(state.lastIntent() == null ? "无" : state.lastIntent().name())
                .append("，pendingClarification=")
                .append(state.pendingClarification() == null ? "无" : state.pendingClarification().name())
                .append("\n");
        if (history != null && !history.isEmpty()) {
            List<ChatMessage> recent = history.subList(
                    Math.max(0, history.size() - MAX_HISTORY_MESSAGES), history.size());
            input.append("最近对话：\n");
            for (ChatMessage item : recent) {
                if (item instanceof UserMessage user) {
                    input.append("用户：").append(user.singleText()).append("\n");
                } else if (item instanceof AiMessage ai && StringUtils.hasText(ai.text())) {
                    input.append("客服：").append(ai.text()).append("\n");
                }
            }
        }
        input.append("当前用户消息：").append(message == null ? "" : message);
        return input.toString();
    }

    private String orNone(String value) {
        return StringUtils.hasText(value) ? value : "无";
    }

    private Optional<RoutingDecision> parse(String raw) {
        String json = stripCodeFence(raw);
        try {
            JsonNode node = objectMapper.readTree(json);
            String intentText = node.path("intent").asText("").toUpperCase(Locale.ROOT);
            if (!StringUtils.hasText(intentText)) {
                return Optional.empty();
            }
            Intent intent = Intent.valueOf(intentText);
            double confidence = Math.max(0.0, Math.min(1.0, node.path("confidence").asDouble(0.85)));
            String reason = node.path("reason").asText("llm");
            List<Intent> parallel = parseParallel(node.path("parallelIntents"), intent);
            return Optional.of(new RoutingDecision(intent, confidence, "llm:" + reason, parallel));
        } catch (Exception ex) {
            log.debug("Invalid supervisor JSON: {}", ex.getMessage());
            return Optional.empty();
        }
    }

    private List<Intent> parseParallel(JsonNode arrayNode, Intent primary) {
        if (arrayNode == null || !arrayNode.isArray()
                || primary == Intent.ESCALATION || primary == Intent.UNKNOWN) {
            return List.of();
        }
        List<Intent> result = new ArrayList<>();
        for (JsonNode element : arrayNode) {
            try {
                Intent candidate = Intent.valueOf(element.asText("").trim().toUpperCase(Locale.ROOT));
                if (candidate != primary && PARALLEL_ALLOWED.contains(candidate) && !result.contains(candidate)) {
                    result.add(candidate);
                }
            } catch (IllegalArgumentException ignored) {
                // Ignore unknown or non-read-only intents proposed by the model.
            }
        }
        return List.copyOf(result);
    }

    private String stripCodeFence(String raw) {
        String value = raw.trim();
        if (value.startsWith("```")) {
            int firstLineEnd = value.indexOf('\n');
            int lastFence = value.lastIndexOf("```");
            if (firstLineEnd > 0 && lastFence > firstLineEnd) {
                value = value.substring(firstLineEnd + 1, lastFence).trim();
            }
        }
        return value;
    }
}
