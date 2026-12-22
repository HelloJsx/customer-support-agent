package com.support.agent.model.dto.ticket;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record HumanReplyRequest(
        @NotBlank(message = "content 不能为空")
        @Size(max = 2000, message = "content 长度不能超过 2000")
        String content) {
}
