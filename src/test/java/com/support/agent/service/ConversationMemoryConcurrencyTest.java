package com.support.agent.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.support.agent.config.MemoryProperties;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.store.memory.chat.InMemoryChatMemoryStore;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class ConversationMemoryConcurrencyTest {

    @Test
    void concurrentWritesToSameConversationDoNotLoseMessages() throws Exception {
        MemoryProperties properties = new MemoryProperties();
        properties.setMaxMessages(100);
        InMemoryChatMemoryStore store = new InMemoryChatMemoryStore();
        ChatMemoryProvider provider = id -> MessageWindowChatMemory.builder()
                .id(id)
                .maxMessages(100)
                .chatMemoryStore(store)
                .build();
        ConversationMemoryService service = new ConversationMemoryService(
                provider, new InMemoryConversationMemoryLock());

        int writers = 16;
        ExecutorService executor = Executors.newFixedThreadPool(writers);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<?>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < writers; i++) {
                int index = i;
                futures.add(executor.submit(() -> {
                    start.await();
                    service.addUserMessage("conv-concurrent", "m" + index);
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }

        List<ChatMessage> history = service.history("conv-concurrent");
        assertThat(history).hasSize(writers);
        Set<String> contents = history.stream()
                .map(message -> ((UserMessage) message).singleText())
                .collect(Collectors.toSet());
        assertThat(contents).hasSize(writers);
    }
}
