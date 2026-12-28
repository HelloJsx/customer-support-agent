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
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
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

    /**
     * Persists accumulated usage in an independent transaction so that a business transaction
     * rollback never loses consumed token cost records.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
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
            entity.setEstimatedCost(estimateCost(
                    pending.model(), pending.inputTokens(), pending.outputTokens()));
            llmUsageRepository.save(entity);
        }
    }

    public void clear() {
        current.remove();
    }

    @Transactional(readOnly = true)
    public UsageSummaryView summary(Instant from, Instant to) {
        Instant fromParam = from == null ? Instant.EPOCH : from;
        Instant toParam = to == null ? Instant.now().plusSeconds(1) : to;

        List<Object[]> totalRows = llmUsageRepository.aggregateTotals(fromParam, toParam);
        Object[] totalRow = totalRows.isEmpty() || totalRows.get(0) == null
                ? new Object[]{0L, 0L, 0L, 0L, BigDecimal.ZERO}
                : totalRows.get(0);

        return new UsageSummaryView(
                from,
                to,
                asLong(totalRow[0]),
                asLong(totalRow[1]),
                asLong(totalRow[2]),
                asLong(totalRow[3]),
                asBigDecimal(totalRow[4]),
                toGroups(llmUsageRepository.aggregateByAgent(fromParam, toParam)),
                toGroups(llmUsageRepository.aggregateByModel(fromParam, toParam)));
    }

    private List<UsageGroup> toGroups(List<Object[]> rows) {
        List<UsageGroup> result = new ArrayList<>(rows.size());
        for (Object[] row : rows) {
            String rawKey = row[0] == null ? "unknown" : row[0].toString();
            result.add(new UsageGroup(
                    rawKey,
                    asLong(row[1]),
                    asLong(row[2]),
                    asLong(row[3]),
                    asLong(row[4]),
                    asBigDecimal(row[5])));
        }
        return result;
    }

    private long asLong(Object value) {
        if (value == null) {
            return 0L;
        }
        return value instanceof Number number ? number.longValue() : Long.parseLong(value.toString());
    }

    private BigDecimal asBigDecimal(Object value) {
        if (value == null) {
            return BigDecimal.ZERO;
        }
        if (value instanceof BigDecimal decimal) {
            return decimal;
        }
        return new BigDecimal(value.toString());
    }

    private BigDecimal estimateCost(String model, int inputTokens, int outputTokens) {
        AiProperties.ModelPrice override = model == null
                ? null
                : aiProperties.getModelPrices().get(model);
        double inputRate = override != null && override.getInputCostPerMillionTokens() != null
                ? override.getInputCostPerMillionTokens()
                : aiProperties.getInputCostPerMillionTokens();
        double outputRate = override != null && override.getOutputCostPerMillionTokens() != null
                ? override.getOutputCostPerMillionTokens()
                : aiProperties.getOutputCostPerMillionTokens();
        BigDecimal inputCost = BigDecimal.valueOf(inputTokens)
                .multiply(BigDecimal.valueOf(inputRate));
        BigDecimal outputCost = BigDecimal.valueOf(outputTokens)
                .multiply(BigDecimal.valueOf(outputRate));
        return inputCost.add(outputCost).divide(ONE_MILLION, 6, RoundingMode.HALF_UP);
    }

    private static final class RequestUsage {
        private final List<PendingUsage> entries = new ArrayList<>();
    }

    private record PendingUsage(String agent, String model, int inputTokens, int outputTokens, int totalTokens) {
    }
}
