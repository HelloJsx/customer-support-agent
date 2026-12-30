package com.support.agent.model.dto.knowledge;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

@Schema(description = "更新知识文档请求")
public record UpdateKnowledgeDocumentRequest(
        @Schema(description = "文档标题", example = "退款政策")
        @NotBlank(message = "title 不能为空")
        @Size(max = 255, message = "title 长度不能超过 255")
        String title,

        @Schema(description = "Markdown 正文内容", example = "# 退款政策\n\n签收后 7 天内可申请无理由退款。")
        @NotBlank(message = "contentMd 不能为空")
        String contentMd) {
}
