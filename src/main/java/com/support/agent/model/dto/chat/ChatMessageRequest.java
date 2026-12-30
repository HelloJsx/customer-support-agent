package com.support.agent.model.dto.chat;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * HTTP request body for chat. {@code customerNo} is optional and only honored for staff/service
 * callers acting on behalf of a customer; for CUSTOMER tokens the server always uses the verified
 * customer number from the token and ignores this field.
 */
@Schema(description = "对话请求")
public record ChatMessageRequest(
        @Schema(description = "客户号；仅员工/服务调用需要，CUSTOMER token 调用时会忽略该字段", example = "CUST-001")
        String customerNo,

        @Schema(description = "会话 ID；为空时自动生成 UUID，传不存在的值会按该 ID 新建会话", example = "2f1c8b0e-1a2b-4c3d-9e8f-0123456789ab")
        @Size(max = 64, message = "conversationId 长度不能超过 64")
        String conversationId,

        @Schema(description = "用户消息内容，不能为空", example = "我的订单 ORD-2026001 想退款")
        @NotBlank(message = "message 不能为空")
        @Size(max = 2000, message = "message 长度不能超过 2000")
        String message,

        @Schema(description = "客户端消息幂等 ID（可选）；同一客户重复提交相同 ID 时只处理一次并返回原响应",
                example = "3f4d9a6e-5b7c-4c1e-9a2f-1b0c2d3e4f50")
        @Size(max = 128, message = "clientMessageId 长度不能超过 128")
        String clientMessageId) {
}
