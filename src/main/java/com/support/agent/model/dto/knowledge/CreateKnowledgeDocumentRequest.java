package com.support.agent.model.dto.knowledge;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record CreateKnowledgeDocumentRequest(
        @NotBlank(message = "docKey 不能为空")
        @Size(max = 128, message = "docKey 长度不能超过 128")
        @Pattern(regexp = "[A-Za-z0-9._-]+", message = "docKey 仅支持字母、数字、点、下划线和连字符")
        String docKey,

        @NotBlank(message = "title 不能为空")
        @Size(max = 255, message = "title 长度不能超过 255")
        String title,

        @NotBlank(message = "contentMd 不能为空")
        String contentMd) {
}
