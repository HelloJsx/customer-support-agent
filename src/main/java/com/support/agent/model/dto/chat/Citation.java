package com.support.agent.model.dto.chat;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * A citation returned by the knowledge agent, pointing at the source document chunk.
 */
@Schema(description = "知识引用")
public record Citation(
        @Schema(description = "来源文档", example = "refund-policy.md") String source,
        @Schema(description = "文档标题", example = "退款政策") String title,
        @Schema(description = "引用片段内容") String snippet,
        @Schema(description = "检索得分", example = "0.87") double score,
        @Schema(description = "文档标题路径", example = "退款政策 > 七天无理由退货") String headingPath,
        @Schema(description = "分块序号", example = "0") int chunkIndex) {

    public Citation(String source, String title, String snippet, double score) {
        this(source, title, snippet, score, null, 0);
    }

    public Citation withScore(double newScore) {
        return new Citation(source, title, snippet, newScore, headingPath, chunkIndex);
    }
}
