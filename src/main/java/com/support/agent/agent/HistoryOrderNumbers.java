package com.support.agent.agent;

import com.support.agent.common.util.OrderNumbers;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import java.util.List;
import java.util.Optional;

/**
 * Resolves an order number from previous user turns so deterministic follow-up questions such as
 * "那物流呢？" can inherit the order mentioned earlier in the same conversation.
 */
public final class HistoryOrderNumbers {

    private HistoryOrderNumbers() {
    }

    public static Optional<String> latest(List<ChatMessage> history) {
        if (history == null || history.isEmpty()) {
            return Optional.empty();
        }
        for (int i = history.size() - 1; i >= 0; i--) {
            if (history.get(i) instanceof UserMessage message && message.hasSingleText()) {
                Optional<String> orderNo = OrderNumbers.extract(message.singleText());
                if (orderNo.isPresent()) {
                    return orderNo;
                }
            }
        }
        return Optional.empty();
    }
}
