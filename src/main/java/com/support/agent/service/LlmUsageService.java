package com.support.agent.service;

import com.support.agent.config.AiProperties;
import com.support.agent.model.dto.usage.UsageGroup;
import com.support.agent.model.dto.usage.UsageSummaryView;
import com.support.agent.model.entity.LlmUsage;
import com.support.agent.repository.LlmUsageRepository;
import dev.langchain4j.model.output.TokenUsage;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Collects token usage for the current chat request on a thread-local basis and persists it when
 * the request finishes. The context is inheritable so LLM calls made by parallel tool / agent
 * virtual threads are attributed to the same request. Deterministic mode records nothing.
 */
@Service
@RequiredArgsConstructor
public class LlmUsageService {

    private static final BigDecimal ONE_MILLION = BigDecimal.valueOf(1_000_000);

    private final LlmUsageRepository llmUsageRepository;
    private final AiProperties aiProperties;
    private final InheritableThreadLocal<RequestUsage> current = new InheritableThreadLocal<>();

    public void begin() {
        current.set(new RequestUsage());
    }

    public void record(String agent, String model, TokenUsage usage) {
        RequestUsage requestUsage = current.get();
        if (requestUsage == null || usage == null) {
            return;
        }
        int input = usage.inputTokenCount() == null ? 0 : usage.inputTokenCount();
        int output = usage.outputTokenCount() == null ? 0 : usage.outputTokenCount();
        int total = usage.totalTokenCount() == null ? input + output : usage.totalTokenCount();
        if (input == 0 && output == 0 && total == 0) {
            return;
        }
        synchronized (requestUsage.entries) {
            requestUsage.entries.add(new PendingUsage(
                    agent == null ? "UNKNOWN" : agent,
                    model,
                    input,
                    output,
                    total));
        }
    }

    @Transactional
    public void flush(UUID ticketId, String conversationId) {
        RequestUsage requestUsage = current.get();
        if (requestUsage == null) {
            return;
        }
        List<PendingUsage> entries;
        synchronized (requestUsage.entries) {
            if (requestUsage.entries.isEmpty()) {
                return;
            }
            entries = new ArrayList<>(requestUsage.entries);
            requestUsage.entries.clear();
        }
        for (PendingUsage pending : entries) {
            LlmUsage entity = new LlmUsage();
            entity.setTicketId(ticketId);
            entity.setConversationId(conversationId);
            entity.setAgent(pending.agent());
            entity.setModel(pending.model());
            entity.setInputTokens(pending.inputTokens());
            entity.setOutputTokens(pending.outputTokens());
            entity.setTotalTokens(pending.totalTokens());
            entity.setEstimatedCost(estimateCost(pending.inputTokens(), pending.outputTokens()));
            llmUsageRepository.save(entity);
        }
    }

    public void clear() {
        current.remove();
    }

    @Transactional(readOnly = true)
    public UsageSummaryView summary(Instant from, Instant to) {
        List<LlmUsage> rows = llmUsageRepository.findAll(Sort.by(Sort.Direction.ASC, "createdAt")).stream()
                .filter(row -> from == null || !row.getCreatedAt().isBefore(from))
                .filter(row -> to == null || row.getCreatedAt().isBefore(to))
                .toList();

        Totals total = new Totals();
        Map<String, Totals> byAgent = new LinkedHashMap<>();
        Map<String, Totals> byModel = new LinkedHashMap<>();
        for (LlmUsage row : rows) {
            total.add(row);
            byAgent.computeIfAbsent(row.getAgent(), key -> new Totals()).add(row);
            String model = row.getModel() == null ? "unknown" : row.getModel();
            byModel.computeIfAbsent(model, key -> new Totals()).add(row);
        }
        return new UsageSummaryView(
                from,
                to,
                total.calls,
                total.inputTokens,
                total.outputTokens,
                total.totalTokens,
                total.estimatedCost,
                toGroups(byAgent),
                toGroups(byModel));
    }

    private List<UsageGroup> toGroups(Map<String, Totals> groups) {
        List<UsageGroup> result = new ArrayList<>();
        for (Map.Entry<String, Totals> entry : groups.entrySet()) {
            Totals value = entry.getValue();
            result.add(new UsageGroup(entry.getKey(), value.calls, value.inputTokens, value.outputTokens,
                    value.totalTokens, value.estimatedCost));
        }
        return result;
    }

    private static final class Totals {
        private long calls;
        private long inputTokens;
        private long outputTokens;
        private long totalTokens;
        private BigDecimal estimatedCost = BigDecimal.ZERO;

        private void add(LlmUsage row) {
            calls++;
            inputTokens += row.getInputTokens();
            outputTokens += row.getOutputTokens();
            totalTokens += row.getTotalTokens();
            estimatedCost = estimatedCost.add(row.getEstimatedCost() == null ? BigDecimal.ZERO : row.getEstimatedCost());
        }
    }

    private BigDecimal estimateCost(int inputTokens, int outputTokens) {
        BigDecimal inputCost = BigDecimal.valueOf(inputTokens)
                .multiply(BigDecimal.valueOf(aiProperties.getInputCostPerMillionTokens()));
        BigDecimal outputCost = BigDecimal.valueOf(outputTokens)
                .multiply(BigDecimal.valueOf(aiProperties.getOutputCostPerMillionTokens()));
        return inputCost.add(outputCost).divide(ONE_MILLION, 6, RoundingMode.HALF_UP);
    }

    private static final class RequestUsage {
        private final List<PendingUsage> entries = new ArrayList<>();
    }

    private record PendingUsage(String agent, String model, int inputTokens, int outputTokens, int totalTokens) {
    }
}
