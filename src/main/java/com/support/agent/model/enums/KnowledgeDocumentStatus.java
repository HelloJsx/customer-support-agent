package com.support.agent.model.enums;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "知识文档状态")
public enum KnowledgeDocumentStatus {
    @Schema(description = "草稿") DRAFT,
    @Schema(description = "已发布") PUBLISHED,
    @Schema(description = "已归档") ARCHIVED
}
