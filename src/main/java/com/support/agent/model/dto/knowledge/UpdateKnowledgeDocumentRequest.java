package com.support.agent.model.dto.knowledge;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record UpdateKnowledgeDocumentRequest(
        @NotBlank(message = "title 不能为空")
        @Size(max = 255, message = "title 长度不能超过 255")
        String title,

        @NotBlank(message = "contentMd 不能为空")
        String contentMd) {
}
