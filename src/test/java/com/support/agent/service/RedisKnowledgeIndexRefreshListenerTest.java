package com.support.agent.service;

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.Message;

class RedisKnowledgeIndexRefreshListenerTest {

    private final KnowledgeIndexSyncService syncService = mock(KnowledgeIndexSyncService.class);
    private final RedisKnowledgeIndexRefreshListener listener =
            new RedisKnowledgeIndexRefreshListener(null, syncService);

    @Test
    void signalTriggersConditionalRefresh() {
        listener.onMessage(mock(Message.class));

        verify(syncService).refreshIfChanged();
    }

    @Test
    void refreshFailureIsSwallowed() {
        doThrow(new RuntimeException("db down")).when(syncService).refreshIfChanged();

        listener.onMessage(mock(Message.class));

        verify(syncService).refreshIfChanged();
    }
}
