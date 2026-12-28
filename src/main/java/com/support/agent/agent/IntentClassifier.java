package com.support.agent.agent;

import dev.langchain4j.data.message.ChatMessage;
import java.util.List;

public interface IntentClassifier {

    RoutingDecision classify(String message, ConversationContextState state, List<ChatMessage> history);

    default RoutingDecision classify(String message) {
        return classify(message, ConversationContextState.empty(), List.of());
    }
}
