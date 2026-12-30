package com.support.agent.model.dto.evaluation;

import com.support.agent.model.enums.EvaluationFeedbackSourceType;
import com.support.agent.model.enums.Intent;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;

@Schema(description = "反馈案例")
public record FeedbackCaseView(
        @Schema(description = "案例 ID") String caseId,
        @Schema(description = "失败样本来源类型") EvaluationFeedbackSourceType sourceType,
        @Schema(description = "来源工单号", example = "T20261224-123456") String sourceTicketNo,
        @Schema(description = "来源会话 ID") String sourceConversationId,
        @Schema(description = "用户问题") String question,
        @Schema(description = "失败回复") String failedAnswer,
        @Schema(description = "参考答案") String referenceAnswer,
        @Schema(description = "期望意图") Intent expectedIntent,
        @Schema(description = "期望调用的工具名前缀") String expectedTool,
        @Schema(description = "是否期望触发审批") boolean expectApproval,
        @Schema(description = "期望回复包含的文本列表") List<String> expectedAnswerContains,
        @Schema(description = "期望回复不包含的文本列表") List<String> expectedAnswerNotContains,
        @Schema(description = "期望引用的知识文档来源列表") List<String> expectedCitationSources,
        @Schema(description = "是否期望有知识引用") Boolean expectCitations,
        @Schema(description = "是否期望追问澄清") Boolean expectClarification,
        @Schema(description = "是否期望拒绝回答") Boolean expectRefusal,
        @Schema(description = "案例分类", example = "REFUND") String category,
        @Schema(description = "创建人", example = "staff-admin") String createdBy,
        @Schema(description = "创建时间（ISO-8601 UTC）") Instant createdAt) {
}
