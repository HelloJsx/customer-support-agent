package com.support.agent.agent.loop;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.model.enums.Intent;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Collects real tool executions for a single request. Used to backfill {@code toolsUsed} (which
 * feeds {@code agent_traces}) from actual executions rather than hard-coded strings.
 */
public class ToolInvocationCollector {

    private static final int RESULT_SUMMARY_LIMIT = 500;

    private final ObjectMapper objectMapper;
    private final Intent intent;
    private final List<ToolInvocation> invocations = new ArrayList<>();

    public ToolInvocationCollector(ObjectMapper objectMapper) {
        this(objectMapper, null);
    }

    public ToolInvocationCollector(ObjectMapper objectMapper, Intent intent) {
        this.objectMapper = objectMapper;
        this.intent = intent;
    }

    public void record(ToolExecutionRequest request, String result, long latencyMs) {
        invocations.add(new ToolInvocation(
                request.name(),
                summarizeArguments(request.arguments()),
                truncate(result),
                latencyMs,
                intent));
    }

    public static ToolInvocation invocation(String name, String argsSummary, String resultSummary,
                                            long latencyMs, Intent intent) {
        return new ToolInvocation(name, argsSummary, truncate(resultSummary), latencyMs, intent);
    }

    public List<ToolInvocation> invocations() {
        return List.copyOf(invocations);
    }

    public static String formatToolCall(ToolInvocation invocation) {
        return invocation.name() + "(" + invocation.argsSummary() + ")";
    }

    public static List<String> formatToolsUsed(List<ToolInvocation> invocations) {
        return invocations.stream().map(ToolInvocationCollector::formatToolCall).toList();
    }

    private String summarizeArguments(String arguments) {
        if (arguments == null || arguments.isBlank()) {
            return "";
        }
        try {
            JsonNode node = objectMapper.readTree(arguments);
            if (node != null && node.isObject()) {
                Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
                if (!fields.hasNext()) {
                    return "";
                }
                JsonNode first = fields.next().getValue();
                if (first == null || first.isNull()) {
                    return "";
                }
                return first.isTextual() ? first.asText() : first.toString();
            }
        } catch (Exception ignored) {
            // Fall through to raw arguments when the payload is not JSON.
        }
        return arguments;
    }

    private static String truncate(String result) {
        if (result == null) {
            return "";
        }
        return result.length() <= RESULT_SUMMARY_LIMIT
                ? result
                : result.substring(0, RESULT_SUMMARY_LIMIT) + "...";
    }

    public record ToolInvocation(String name, String argsSummary, String resultSummary,
                                 long latencyMs, Intent intent) {

        public ToolInvocation(String name, String argsSummary, String resultSummary, long latencyMs) {
            this(name, argsSummary, resultSummary, latencyMs, null);
        }
    }
}
