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
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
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

    @Operation(summary = "发送对话消息",
            description = "同步完成意图路由、工单挂载、专家 Agent 处理、Reviewer 复核与消息落库。"
                    + "权限：CUSTOMER / AGENT / ADMIN / SERVICE；CUSTOMER 只能访问自身 customerNo 的会话。"
                    + "敏感操作（如退款）只创建待审批单，不会直接执行。"
                    + "同一客户限流 30 次/分钟（HTTP 429，code=42900），并发上限 2（HTTP 429，code=42901）。")
    @PostMapping
    public ApiResponse<ChatResponse> chat(@Valid @RequestBody ChatMessageRequest request) {
        ChatRequest command = toCommand(request);
        try (ChatAdmissionService.Permit ignored = chatAdmissionService.acquire(command.customerNo())) {
            return ApiResponse.ok(orchestrator.chat(command));
        }
    }

    @Operation(summary = "流式对话（SSE）",
            description = "以 SSE 返回对话过程，事件类型：meta（会话/工单与意图）、token（增量文本 delta）、"
                    + "progress（处理进度 message）、replace（最终答案全量替换 content）、done（完整 ChatResponse）、"
                    + "error（错误 code/message）。权限和限流规则同 POST /api/v1/chat。"
                    + "需要实时输出时使用，Apifox 中仅支持手动调试。")
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chatStream(@Valid @RequestBody ChatMessageRequest request) {
        return streamingChatService.stream(toCommand(request));
    }

    private ChatRequest toCommand(ChatMessageRequest request) {
        String customerNo = accessGuard.resolveCustomerNo(request.customerNo());
        return new ChatRequest(customerNo, request.conversationId(), request.message(),
                request.clientMessageId());
    }

    @Operation(summary = "查询会话消息历史",
            description = "分页获取指定会话的消息列表，支持按消息 ID 游标和时间过滤。"
                    + "权限：CUSTOMER / AGENT / ADMIN / SERVICE；CUSTOMER 只能查看自身会话。")
    @GetMapping("/{conversationId}/messages")
    public ApiResponse<List<MessageView>> history(
            @Parameter(description = "会话 ID", example = "2f1c8b0e-1a2b-4c3d-9e8f-0123456789ab")
            @PathVariable String conversationId,
            @Parameter(description = "只返回该消息 ID 之后的消息（游标分页）")
            @RequestParam(required = false) String afterId,
            @Parameter(description = "只返回该时间之后的消息（ISO-8601 UTC）", example = "2026-01-01T00:00:00Z")
            @RequestParam(required = false) String since,
            @Parameter(description = "返回条数上限，默认 100，范围 1~500", example = "100")
            @RequestParam(defaultValue = "100") @Min(1) @Max(500) int limit) {
        requireConversationAccess(conversationId);
        UUID parsedAfterId = parseAfterId(afterId);
        Instant parsedSince = parseSince(since);
        return ApiResponse.ok(ticketService.messages(conversationId, parsedAfterId, parsedSince, limit));
    }

    @Operation(summary = "订阅会话实时事件（SSE）",
            description = "订阅指定会话的新消息事件，事件名为 message，数据为新增消息 MessageView；"
                    + "每 app.agent.conversation-events-heartbeat（默认 15s）发送一次 SSE 注释心跳保持连接。"
                    + "权限：CUSTOMER / AGENT / ADMIN / SERVICE；CUSTOMER 只能订阅自身会话。"
                    + "Apifox 中仅支持手动调试。")
    @GetMapping(value = "/{conversationId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(
            @Parameter(description = "会话 ID", example = "2f1c8b0e-1a2b-4c3d-9e8f-0123456789ab")
            @PathVariable String conversationId,
            HttpServletResponse response) {
        requireConversationAccess(conversationId);
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache");
        response.setHeader("X-Accel-Buffering", "no");
        return conversationEventService.subscribe(conversationId);
    }

    @Operation(summary = "清空会话记忆",
            description = "清空指定会话的短期记忆（不删除已落库的消息记录）。"
                    + "权限：CUSTOMER / AGENT / ADMIN / SERVICE；CUSTOMER 只能操作自身会话。")
    @DeleteMapping("/{conversationId}/memory")
    public ApiResponse<Void> clearMemory(
            @Parameter(description = "会话 ID", example = "2f1c8b0e-1a2b-4c3d-9e8f-0123456789ab")
            @PathVariable String conversationId) {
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
