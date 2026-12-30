package com.support.agent.model.dto.knowledge;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

@Schema(description = "创建知识文档请求")
public record CreateKnowledgeDocumentRequest(
        @Schema(description = "文档唯一标识，仅支持字母、数字、点、下划线和连字符", example = "refund-policy-v2")
        @NotBlank(message = "docKey 不能为空")
        @Size(max = 128, message = "docKey 长度不能超过 128")
        @Pattern(regexp = "[A-Za-z0-9._-]+", message = "docKey 仅支持字母、数字、点、下划线和连字符")
        String docKey,

        @Schema(description = "文档标题", example = "退款政策 v2")
        @NotBlank(message = "title 不能为空")
        @Size(max = 255, message = "title 长度不能超过 255")
        String title,

        @Schema(description = "Markdown 正文内容", example = "# 退款政策\n\n签收后 7 天内可申请无理由退款。")
        @NotBlank(message = "contentMd 不能为空")
        String contentMd) {
}
