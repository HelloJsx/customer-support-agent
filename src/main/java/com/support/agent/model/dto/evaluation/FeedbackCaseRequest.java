package com.support.agent.model.dto.evaluation;

import com.support.agent.model.enums.EvaluationFeedbackSourceType;
import com.support.agent.model.enums.Intent;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/**
 * Optional overrides when converting a conversation/ticket failure sample into an evaluation case.
 * All fields may be omitted for a one-click conversion using inferred defaults.
 */
@Schema(description = "反馈案例创建请求（所有字段可选，省略时使用推断默认值）")
public record FeedbackCaseRequest(
        @Schema(description = "失败样本来源类型") EvaluationFeedbackSourceType sourceType,
        @Schema(description = "期望意图") Intent expectedIntent,
        @Schema(description = "期望调用的工具名前缀", example = "refund_createDraft") String expectedTool,
        @Schema(description = "是否期望触发审批") Boolean expectApproval,
        @Schema(description = "期望回复包含的文本列表") List<String> expectedAnswerContains,
        @Schema(description = "期望回复不包含的文本列表") List<String> expectedAnswerNotContains,
        @Schema(description = "期望引用的知识文档来源列表") List<String> expectedCitationSources,
        @Schema(description = "是否期望有知识引用") Boolean expectCitations,
        @Schema(description = "是否期望追问澄清") Boolean expectClarification,
        @Schema(description = "是否期望拒绝回答") Boolean expectRefusal,
        @Schema(description = "案例分类", example = "REFUND") String category,
        @Schema(description = "参考答案") String referenceAnswer) {
}
