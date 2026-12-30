package com.support.agent.model.dto.knowledge;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

@Schema(description = "知识检索请求")
public record KnowledgeSearchRequest(
        @Schema(description = "检索问题", example = "签收后几天内可以无理由退款")
        @NotBlank(message = "query 不能为空") String query,

        @Schema(description = "返回条数上限，范围 1~10，不传时使用服务端默认 top-k", example = "4")
        @Min(1) @Max(10) Integer topK) {
}
