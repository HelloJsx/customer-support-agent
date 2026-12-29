package com.support.agent.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.support.agent.agent.AgentOrchestrator;
import com.support.agent.agent.ChatStreamListener;
import com.support.agent.common.async.AsyncContextPropagation;
import com.support.agent.common.exception.BusinessException;
import com.support.agent.common.exception.ErrorCode;
import com.support.agent.common.observability.TraceSpans;
import com.support.agent.config.AgentProperties;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.dto.chat.StreamMeta;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Bridges the blocking agent pipeline to Server-Sent Events on a virtual thread.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StreamingChatService {

    private final AgentOrchestrator orchestrator;
    private final ObjectMapper objectMapper;
    private final AgentProperties agentProperties;
    private final TraceSpans traceSpans;
    private final ChatAdmissionService chatAdmissionService;
    private final ExecutorService executor = AsyncContextPropagation.newVirtualThreadExecutor();

    public SseEmitter stream(ChatRequest request) {
        ChatAdmissionService.Permit permit = chatAdmissionService.acquire(request.customerNo());
        SseEmitter emitter = new SseEmitter(agentProperties.getSseTimeout().toMillis());
        emitter.onTimeout(emitter::complete);
        emitter.onError(error -> log.debug("SSE connection error: {}", error.getMessage()));
        try {
            executor.submit(traceSpans.wrapContext(() -> {
                try {
                    orchestrator.chatStreaming(request, new ChatStreamListener() {
                        @Override
                        public void onMeta(StreamMeta meta) {
                            send(emitter, "meta", meta);
                        }

                        @Override
                        public void onToken(String delta) {
                            send(emitter, "token", Map.of("delta", delta));
                        }

                        @Override
                        public void onProgress(String message) {
                            send(emitter, "progress", Map.of("message", message == null ? "" : message));
                        }

                        @Override
                        public void onReplace(String finalAnswer) {
                            send(emitter, "replace", Map.of("content", finalAnswer == null ? "" : finalAnswer));
                        }

                        @Override
                        public void onDone(ChatResponse response) {
                            send(emitter, "done", response);
                        }
                    });
                } catch (BusinessException ex) {
                    sendError(emitter, ex.errorCode().code(), ex.getMessage());
                } catch (Exception ex) {
                    log.error("Streaming chat failed", ex);
                    sendError(emitter, ErrorCode.INTERNAL_ERROR.code(), ErrorCode.INTERNAL_ERROR.defaultMessage());
                } finally {
                    permit.close();
                    emitter.complete();
                }
            }));
        } catch (RuntimeException ex) {
            permit.close();
            throw ex;
        }
        return emitter;
    }

    private void send(SseEmitter emitter, String event, Object data) {
        try {
            String json = objectMapper.writeValueAsString(data);
            emitter.send(SseEmitter.event().name(event).data(json, MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException ex) {
            log.debug("Failed to send SSE event '{}': {}", event, ex.getMessage());
        }
    }

    private void sendError(SseEmitter emitter, int code, String message) {
        send(emitter, "error", Map.of("code", code, "message", message == null ? "" : message));
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}
