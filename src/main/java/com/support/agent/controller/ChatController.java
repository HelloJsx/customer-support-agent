package com.support.agent.controller;

import com.support.agent.agent.AgentOrchestrator;
import com.support.agent.common.api.ApiResponse;
import com.support.agent.common.exception.BusinessException;
import com.support.agent.model.dto.chat.ChatMessageRequest;
import com.support.agent.model.dto.chat.ChatRequest;
import com.support.agent.model.dto.chat.ChatResponse;
import com.support.agent.model.dto.chat.MessageView;
import com.support.agent.security.ClientAccessGuard;
import com.support.agent.service.ChatAdmissionService;
import com.support.agent.service.ConversationEventService;
import com.support.agent.service.ConversationMemoryService;
import com.support.agent.service.ConversationService;
import com.support.agent.service.StreamingChatService;
import com.support.agent.service.TicketService;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.util.StringUtils;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Tag(name = "Chat", description = "多轮对话入口")
@RestController
@RequestMapping("/api/v1/chat")
@RequiredArgsConstructor
@Validated
public class ChatController {

    private final AgentOrchestrator orchestrator;
    private final TicketService ticketService;
    private final ConversationService conversationService;
    private final ConversationMemoryService memoryService;
    private final ClientAccessGuard accessGuard;
    private final ChatAdmissionService chatAdmissionService;
    private final StreamingChatService streamingChatService;
    private final ConversationEventService conversationEventService;

    @PostMapping
    public ApiResponse<ChatResponse> chat(@Valid @RequestBody ChatMessageRequest request) {
        ChatRequest command = toCommand(request);
        try (ChatAdmissionService.Permit ignored = chatAdmissionService.acquire(command.customerNo())) {
            return ApiResponse.ok(orchestrator.chat(command));
        }
    }

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chatStream(@Valid @RequestBody ChatMessageRequest request) {
        return streamingChatService.stream(toCommand(request));
    }

    private ChatRequest toCommand(ChatMessageRequest request) {
        String customerNo = accessGuard.resolveCustomerNo(request.customerNo());
        return new ChatRequest(customerNo, request.conversationId(), request.message());
    }

    @GetMapping("/{conversationId}/messages")
    public ApiResponse<List<MessageView>> history(
            @PathVariable String conversationId,
            @RequestParam(required = false) String afterId,
            @RequestParam(required = false) String since,
            @RequestParam(defaultValue = "100") @Min(1) @Max(500) int limit) {
        requireConversationAccess(conversationId);
        UUID parsedAfterId = parseAfterId(afterId);
        Instant parsedSince = parseSince(since);
        return ApiResponse.ok(ticketService.messages(conversationId, parsedAfterId, parsedSince, limit));
    }

    @GetMapping(value = "/{conversationId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@PathVariable String conversationId) {
        requireConversationAccess(conversationId);
        return conversationEventService.subscribe(conversationId);
    }

    @DeleteMapping("/{conversationId}/memory")
    public ApiResponse<Void> clearMemory(@PathVariable String conversationId) {
        requireConversationAccess(conversationId);
        memoryService.clear(conversationId);
        return ApiResponse.ok(null);
    }

    private UUID parseAfterId(String afterId) {
        if (!StringUtils.hasText(afterId)) {
            return null;
        }
        try {
            return UUID.fromString(afterId.trim());
        } catch (IllegalArgumentException ex) {
            throw BusinessException.badRequest("afterId 格式不正确");
        }
    }

    private Instant parseSince(String since) {
        if (!StringUtils.hasText(since)) {
            return null;
        }
        try {
            return Instant.parse(since.trim());
        } catch (DateTimeParseException ex) {
            throw BusinessException.badRequest("since 需为 ISO-8601 时间，例如 2026-01-01T00:00:00Z");
        }
    }

    private void requireConversationAccess(String conversationId) {
        accessGuard.requireCustomerAccess(conversationService.get(conversationId).getCustomerNo());
    }
}
