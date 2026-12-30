package com.support.agent.agent.loop;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.TokenUsage;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Queue-driven StreamingChatModel stub for exercising streaming tool-call rounds deterministically.
 */
public class ScriptedStreamingToolLoopChatModel implements StreamingChatModel {

    private final Deque<Step> script = new ArrayDeque<>();
    private final List<ChatRequest> requests = new ArrayList<>();

    public void enqueueText(String... tokens) {
        enqueueText(null, tokens);
    }

    public void enqueueText(TokenUsage usage, String... tokens) {
        script.add(new Step(List.of(tokens), AiMessage.from(String.join("", tokens)), usage, null));
    }

    public void enqueueToolCall(AiMessage toolCallMessage) {
        script.add(new Step(List.of(), toolCallMessage, null, null));
    }

    public void enqueueFailure(RuntimeException failure) {
        script.add(new Step(List.of(), null, null, failure));
    }

    public void reset() {
        script.clear();
        requests.clear();
    }

    public List<ChatRequest> requests() {
        return List.copyOf(requests);
    }

    @Override
    public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
        requests.add(request);
        Step step = script.poll();
        if (step == null) {
            throw new IllegalStateException("No scripted streaming response left");
        }
        for (String token : step.tokens()) {
            handler.onPartialResponse(token);
        }
        if (step.failure() != null) {
            handler.onError(step.failure());
            return;
        }
        ChatResponse.Builder builder = ChatResponse.builder().aiMessage(step.message());
        if (step.usage() != null) {
            builder.tokenUsage(step.usage());
        }
        handler.onCompleteResponse(builder.build());
    }

    private record Step(List<String> tokens, AiMessage message, TokenUsage usage, RuntimeException failure) {
    }
}
