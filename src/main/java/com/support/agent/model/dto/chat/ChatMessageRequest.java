package com.support.agent.model.dto.chat;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * HTTP request body for chat. {@code customerNo} is optional and only honored for staff/service
 * callers acting on behalf of a customer; for CUSTOMER tokens the server always uses the verified
 * customer number from the token and ignores this field.
 */
public record ChatMessageRequest(
        String customerNo,

        @Size(max = 64, message = "conversationId 长度不能超过 64")
        String conversationId,

        @NotBlank(message = "message 不能为空")
        @Size(max = 2000, message = "message 长度不能超过 2000")
        String message) {
}
