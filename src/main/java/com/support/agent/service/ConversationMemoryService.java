package com.support.agent.service;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Short-term conversation memory. Backed by Redis in distributed deployments and by an in-memory
 * store for local development. The durable transcript lives in the ticket_messages table. All
 * read-modify-write operations are serialized per conversation by {@link ConversationMemoryLock}
 * to prevent concurrent writes from overwriting each other.
 */
@Service
@RequiredArgsConstructor
public class ConversationMemoryService {

    private final ChatMemoryProvider chatMemoryProvider;
    private final ConversationMemoryLock conversationMemoryLock;

    public List<ChatMessage> history(String conversationId) {
        return conversationMemoryLock.execute(conversationId,
                () -> List.copyOf(memory(conversationId).messages()));
    }

    public void addUserMessage(String conversationId, String content) {
        conversationMemoryLock.execute(conversationId, () -> {
            memory(conversationId).add(UserMessage.from(content));
            return null;
        });
    }

    public void addAssistantMessage(String conversationId, String content) {
        conversationMemoryLock.execute(conversationId, () -> {
            memory(conversationId).add(AiMessage.from(content));
            return null;
        });
    }

    /**
     * Appends a completed user/assistant turn in one locked step so a failed request never leaves
     * an unanswered user message in memory.
     */
    public void addTurn(String conversationId, String userContent, String assistantContent) {
        conversationMemoryLock.execute(conversationId, () -> {
            ChatMemory memory = memory(conversationId);
            memory.add(UserMessage.from(userContent));
            memory.add(AiMessage.from(assistantContent));
            return null;
        });
    }

    /**
     * Replaces the short-term memory with messages rebuilt from the durable transcript (used when
     * the post-commit memory update failed).
     */
    public void replaceHistory(String conversationId, List<ChatMessage> messages) {
        conversationMemoryLock.execute(conversationId, () -> {
            ChatMemory memory = memory(conversationId);
            memory.clear();
            if (messages != null) {
                for (ChatMessage message : messages) {
                    memory.add(message);
                }
            }
            return null;
        });
    }

    public void clear(String conversationId) {
        conversationMemoryLock.execute(conversationId, () -> {
            memory(conversationId).clear();
            return null;
        });
    }

    private ChatMemory memory(String conversationId) {
        return chatMemoryProvider.get(conversationId);
    }
}
