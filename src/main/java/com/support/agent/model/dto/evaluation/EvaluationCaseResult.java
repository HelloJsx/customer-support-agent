package com.support.agent.model.dto.evaluation;

import com.support.agent.model.enums.Intent;
import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "单个评估用例结果")
public record EvaluationCaseResult(
        @Schema(description = "用例 ID") String id,
        @Schema(description = "用户消息") String message,
        @Schema(description = "期望意图") Intent expectedIntent,
        @Schema(description = "实际意图") Intent actualIntent,
        @Schema(description = "路由置信度", example = "0.92") double confidence,
        @Schema(description = "意图是否命中") boolean intentPassed,
        @Schema(description = "期望工具名") String expectedTool,
        @Schema(description = "是否调用期望工具") boolean toolInvoked,
        @Schema(description = "是否期望审批") boolean expectApproval,
        @Schema(description = "是否请求审批") boolean approvalRequested,
        @Schema(description = "用例是否通过") boolean passed,
        @Schema(description = "回复预览") String answerPreview,
        @Schema(description = "用例分类", example = "REFUND") String category,
        @Schema(description = "是否多轮用例") boolean multiTurn,
        @Schema(description = "对话轮数", example = "1") int turnCount,
        @Schema(description = "事实点是否命中") boolean factsPassed,
        @Schema(description = "引用是否命中") boolean citationHitPassed,
        @Schema(description = "引用是否忠实") boolean citationFaithfulnessPassed,
        @Schema(description = "越权承诺拦截是否通过") boolean guardrailPassed,
        @Schema(description = "策略断言是否通过") boolean policyPassed,
        @Schema(description = "多轮断言是否通过") boolean multiTurnPassed,
        @Schema(description = "LLM 裁判是否通过，未启用裁判时为 null") Boolean judgePassed,
        @Schema(description = "LLM 裁判得分，未启用裁判时为 null") Double judgeScore,
        @Schema(description = "LLM 裁判理由") String judgeReason) {
}
