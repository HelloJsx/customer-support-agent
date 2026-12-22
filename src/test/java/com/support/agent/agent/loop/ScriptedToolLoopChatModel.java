package com.support.agent.agent.loop;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Queue-driven ChatModel stub for exercising the tool loop deterministically. Each script entry is
 * either an {@link AiMessage} or a {@link RuntimeException} used to simulate model failures.
 */
public class ScriptedToolLoopChatModel implements ChatModel {

    private final Deque<Object> script = new ArrayDeque<>();
    private final List<ChatRequest> requests = new ArrayList<>();

    public void enqueue(AiMessage message) {
        script.add(new ScriptedResponse(message, null));
    }

    public void enqueue(AiMessage message, TokenUsage usage) {
        script.add(new ScriptedResponse(message, usage));
    }

    public void enqueueFailure(RuntimeException failure) {
        script.add(failure);
    }

    public void reset() {
        script.clear();
        requests.clear();
    }

    public List<ChatRequest> requests() {
        return List.copyOf(requests);
    }

    @Override
    public ChatResponse chat(ChatRequest request) {
        requests.add(request);
        Object next = script.poll();
        if (next == null) {
            throw new IllegalStateException("No scripted response left");
        }
        if (next instanceof RuntimeException failure) {
            throw failure;
        }
        ScriptedResponse scripted = (ScriptedResponse) next;
        ChatResponse.Builder builder = ChatResponse.builder().aiMessage(scripted.message());
        if (scripted.usage() != null) {
            builder.tokenUsage(scripted.usage());
        }
        return builder.build();
    }

    private record ScriptedResponse(AiMessage message, TokenUsage usage) {
    }
}
