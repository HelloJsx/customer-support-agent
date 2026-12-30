package com.support.agent.model.dto.ticket;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

@Schema(description = "人工回复请求")
public record HumanReplyRequest(
        @Schema(description = "回复内容", example = "您好，已收到您的退款申请，正在为您处理。")
        @NotBlank(message = "content 不能为空")
        @Size(max = 2000, message = "content 长度不能超过 2000")
        String content) {
}
