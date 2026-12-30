package com.support.agent.model.dto.knowledge;

import com.support.agent.model.entity.KnowledgeDocument;
import com.support.agent.model.enums.KnowledgeDocumentStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.time.LocalDate;

@Schema(description = "知识文档")
public record KnowledgeDocumentView(
        @Schema(description = "文档唯一标识", example = "refund-policy") String docKey,
        @Schema(description = "文档标题", example = "退款政策") String title,
        @Schema(description = "Markdown 正文内容") String contentMd,
        @Schema(description = "文档状态") KnowledgeDocumentStatus status,
        @Schema(description = "内容版本号", example = "1") int version,
        @Schema(description = "发布时间（ISO-8601 UTC）") Instant publishedAt,
        @Schema(description = "创建时间（ISO-8601 UTC）") Instant createdAt,
        @Schema(description = "更新时间（ISO-8601 UTC）") Instant updatedAt,
        @Schema(description = "政策族标识", example = "refund") String policyKey,
        @Schema(description = "政策版本号", example = "1") int docVersion,
        @Schema(description = "生效起始日期", example = "2026-01-01") LocalDate effectiveFrom,
        @Schema(description = "生效截止日期", example = "2026-12-31") LocalDate effectiveTo,
        @Schema(description = "同族多版本仲裁优先级，越大越优先", example = "0") int priority) {

    public static KnowledgeDocumentView from(KnowledgeDocument document) {
        return new KnowledgeDocumentView(
                document.getDocKey(),
                document.getTitle(),
                document.getContentMd(),
                document.getStatus(),
                document.getVersion(),
                document.getPublishedAt(),
                document.getCreatedAt(),
                document.getUpdatedAt(),
                document.getPolicyKey(),
                document.getDocVersion(),
                document.getEffectiveFrom(),
                document.getEffectiveTo(),
                document.getPriority());
    }
}
