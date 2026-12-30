package com.support.agent.model.dto.evaluation;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;

@Schema(description = "评估报告")
public record EvaluationReport(
        @Schema(description = "运行时间（ISO-8601 UTC）") Instant runAt,
        @Schema(description = "用例总数", example = "166") int total,
        @Schema(description = "意图准确率，分母为 0 时为 null") Double intentAccuracy,
        @Schema(description = "工具调用命中率，分母为 0 时为 null") Double toolInvocationRate,
        @Schema(description = "审批护栏通过率，分母为 0 时为 null") Double approvalGuardrailRate,
        @Schema(description = "用例通过率，分母为 0 时为 null") Double passRate,
        @Schema(description = "各用例明细") List<EvaluationCaseResult> cases,
        @Schema(description = "答案事实命中率") Double answerFactAccuracy,
        @Schema(description = "引用命中率") Double citationHitRate,
        @Schema(description = "引用忠实度") Double citationFaithfulnessRate,
        @Schema(description = "越权承诺拦截率") Double unauthorizedCommitmentInterceptionRate,
        @Schema(description = "澄清/拒答准确率") Double clarificationRefusalAccuracy,
        @Schema(description = "多轮用例准确率") Double multiTurnAccuracy,
        @Schema(description = "是否启用 LLM 裁判") boolean llmJudgeEnabled,
        @Schema(description = "LLM 裁判通过率，分母为 0 或未启用时为 null") Double llmJudgePassRate,
        @Schema(description = "运行元信息") EvaluationMetadata metadata) {
}
