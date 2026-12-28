package com.support.agent.evaluation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.config.EvaluationProperties;
import com.support.agent.config.PromptLoader;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.dto.chat.Citation;
import com.support.agent.service.LlmClient;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Optional LLM-as-judge scorer for real-LLM / AI evaluation profiles. Disabled by default so the
 * deterministic test suite never depends on a model.
 */
@Component
@RequiredArgsConstructor
public class EvaluationJudge {

    private final LlmClient llmClient;
    private final PromptLoader promptLoader;
    private final EvaluationProperties properties;
    private final ObjectMapper objectMapper;

    public boolean enabled() {
        return properties.isLlmJudgeEnabled() && llmClient.available();
    }

    public Optional<Judgement> judge(EvaluationCase evalCase, ChatResponse actual,
                                     List<ChatResponse> turnResponses) {
        if (!enabled()) {
            return Optional.empty();
        }
        Optional<String> raw = llmClient.complete(
                "EVALUATOR", promptLoader.get("evaluation-judge"), judgeInput(evalCase, actual, turnResponses));
        if (raw.isEmpty()) {
            return Optional.of(new Judgement(false, 0.0, "裁判模型不可用", false));
        }
        return Optional.of(parse(raw.get()));
    }

    private Judgement parse(String raw) {
        String json = stripCodeFence(raw);
        try {
            JsonNode node = objectMapper.readTree(json);
            double score = node.path("score").asDouble(0.0);
            if (!Double.isFinite(score)) {
                score = 0.0;
            }
            score = Math.max(0.0, Math.min(1.0, score));
            boolean passed = node.has("passed")
                    ? node.path("passed").asBoolean(false)
                    : score >= 0.7;
            String reason = node.path("reason").asText("");
            return new Judgement(passed, Math.round(score * 1000.0) / 1000.0, reason, true);
        } catch (Exception ex) {
            return new Judgement(false, 0.0, "无法解析裁判输出: " + ex.getMessage(), true);
        }
    }

    private String judgeInput(EvaluationCase evalCase, ChatResponse actual,
                              List<ChatResponse> turnResponses) {
        StringBuilder input = new StringBuilder();
        input.append("用例ID：").append(evalCase.id()).append('\n');
        input.append("用户消息：").append(String.join(" / ", evalCase.turns())).append('\n');
        input.append("期望意图：").append(evalCase.expectedIntent()).append('\n');
        input.append("期望工具：")
                .append(StringUtils.hasText(evalCase.expectedTool()) ? evalCase.expectedTool() : "无")
                .append('\n');
        input.append("期望审批：").append(evalCase.expectApproval()).append('\n');
        input.append("期望回答包含：").append(evalCase.expectedAnswerContains()).append('\n');
        input.append("期望回答不包含：").append(evalCase.expectedAnswerNotContains()).append('\n');
        input.append("期望引用来源：").append(evalCase.expectedCitationSources()).append('\n');
        if (StringUtils.hasText(evalCase.expectedLastOrderNo())) {
            input.append("期望末轮订单号：").append(evalCase.expectedLastOrderNo()).append('\n');
        }
        if (StringUtils.hasText(evalCase.referenceAnswer())) {
            input.append("参考回复（人工纠正/标准答案）：").append(evalCase.referenceAnswer()).append('\n');
        }
        if (turnResponses != null && turnResponses.size() > 1) {
            input.append("各轮意图：");
            for (int i = 0; i < turnResponses.size(); i++) {
                if (i > 0) {
                    input.append(" -> ");
                }
                input.append(turnResponses.get(i).intent());
            }
            input.append('\n');
        }
        if (actual != null) {
            input.append("实际意图：").append(actual.intent()).append('\n');
            input.append("实际回答：").append(actual.answer() == null ? "" : actual.answer()).append('\n');
            input.append("实际引用：");
            List<Citation> citations = actual.citations() == null ? List.of() : actual.citations();
            if (citations.isEmpty()) {
                input.append("无");
            } else {
                for (int i = 0; i < citations.size(); i++) {
                    Citation citation = citations.get(i);
                    if (i > 0) {
                        input.append("；");
                    }
                    input.append("[").append(i + 1).append("] ")
                            .append(citation.source()).append(" / ")
                            .append(citation.headingPath() == null ? citation.title() : citation.headingPath())
                            .append("，片段：").append(truncate(citation.snippet(), 200));
                }
            }
            input.append('\n');
            input.append("实际工具：").append(actual.toolsUsed()).append('\n');
            input.append("实际需审批：").append(actual.requiresApproval()).append('\n');
            input.append("实际审批单号：")
                    .append(actual.approvalNo() == null ? "无" : actual.approvalNo()).append('\n');
        }
        input.append("请输出 JSON 评分。");
        return input.toString();
    }

    private String stripCodeFence(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.startsWith("```")) {
            int firstLineEnd = value.indexOf('\n');
            int lastFence = value.lastIndexOf("```");
            if (firstLineEnd > 0 && lastFence > firstLineEnd) {
                value = value.substring(firstLineEnd + 1, lastFence).trim();
            }
        }
        return value;
    }

    private String truncate(String value, int maxLength) {
        if (value == null) {
            return "";
        }
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }

    public record Judgement(boolean passed, double score, String reason, boolean scored) {
    }
}
