package com.support.agent.agent;

import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.dto.chat.StreamMeta;

public interface ChatStreamListener {

    void onMeta(StreamMeta meta);

    void onToken(String delta);

    void onDone(ChatResponse response);
}
