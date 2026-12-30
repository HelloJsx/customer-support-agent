package com.support.agent.model.dto.knowledge;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;

@Schema(description = "知识库重建索引结果")
public record ReindexResult(
        @Schema(description = "索引文档数量", example = "12") int documents,
        @Schema(description = "索引分块数量", example = "86") int segments,
        @Schema(description = "索引完成时间（ISO-8601 UTC）") Instant indexedAt) {
}
