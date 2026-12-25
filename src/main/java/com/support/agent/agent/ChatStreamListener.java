package com.support.agent.agent;

import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.dto.chat.StreamMeta;

public interface ChatStreamListener {

    void onMeta(StreamMeta meta);

    void onToken(String delta);

    default void onProgress(String message) {
    }

    /**
     * Sent when tokens were already streamed to the client (or partial streaming failed) and the
     * final reviewed answer differs. Clients must replace the previously displayed content with
     * this final answer.
     */
    default void onReplace(String finalAnswer) {
    }

    void onDone(ChatResponse response);
}
