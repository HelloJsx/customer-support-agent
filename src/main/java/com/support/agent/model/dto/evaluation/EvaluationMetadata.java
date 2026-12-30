package com.support.agent.model.dto.evaluation;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "评估运行元信息")
public record EvaluationMetadata(
        @Schema(description = "运行模式，如规则/LLM") String mode,
        @Schema(description = "LLM 模型名") String modelName,
        @Schema(description = "Prompt 版本") String promptVersion,
        @Schema(description = "知识库版本") String knowledgeVersion,
        @Schema(description = "评估数据集来源") String dataset,
        @Schema(description = "数据集用例数量", example = "166") int datasetCount,
        @Schema(description = "是否启用向量检索") boolean vectorSearchEnabled,
        @Schema(description = "数据集版本") String datasetVersion,
        @Schema(description = "本次附加的反馈案例数量", example = "0") int feedbackCaseCount) {
}
