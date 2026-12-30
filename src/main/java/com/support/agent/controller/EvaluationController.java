package com.support.agent.controller;

import com.support.agent.common.api.ApiResponse;
import com.support.agent.evaluation.EvaluationFeedbackService;
import com.support.agent.evaluation.EvaluationService;
import com.support.agent.model.dto.evaluation.EvaluationReport;
import com.support.agent.model.dto.evaluation.FeedbackCaseRequest;
import com.support.agent.model.dto.evaluation.FeedbackCaseView;
import com.support.agent.security.AuthPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "Evaluation", description = "评估集回归与线上失败案例回流")
@RestController
@RequestMapping("/api/v1/evaluation")
@RequiredArgsConstructor
public class EvaluationController {

    private final EvaluationService evaluationService;
    private final EvaluationFeedbackService evaluationFeedbackService;

    @Operation(summary = "运行评估集回归",
            description = "执行离线评估数据集并返回指标报告（每个用例使用独立会话，结束后清理 eval- 数据）。"
                    + "权限：ADMIN / SERVICE。评估耗时较长。")
    @PreAuthorize("hasAnyRole('ADMIN', 'SERVICE')")
    @PostMapping("/run")
    public ApiResponse<EvaluationReport> run() {
        return ApiResponse.ok(evaluationService.run());
    }

    @Operation(summary = "查询反馈案例列表",
            description = "列出由线上失败样本沉淀的评估反馈案例。权限：ADMIN / SERVICE。")
    @PreAuthorize("hasAnyRole('ADMIN', 'SERVICE')")
    @GetMapping("/cases")
    public ApiResponse<List<FeedbackCaseView>> feedbackCases() {
        return ApiResponse.ok(evaluationFeedbackService.list());
    }

    @Operation(summary = "从工单生成反馈案例",
            description = "将指定工单的最新失败样本转换为评估反馈案例，重复调用幂等。"
                    + "请求体可省略以使用推断默认值。权限：ADMIN / SERVICE。")
    @PreAuthorize("hasAnyRole('ADMIN', 'SERVICE')")
    @PostMapping("/cases/from-ticket/{ticketNo}")
    public ApiResponse<FeedbackCaseView> fromTicket(
            @Parameter(description = "工单号", example = "T20261224-123456") @PathVariable String ticketNo,
            @RequestBody(required = false) FeedbackCaseRequest request) {
        return ApiResponse.created(evaluationFeedbackService.createFromTicket(ticketNo, request, currentOperator()));
    }

    @Operation(summary = "从会话生成反馈案例",
            description = "将指定会话的最新失败样本转换为评估反馈案例，重复调用幂等。"
                    + "请求体可省略以使用推断默认值。权限：ADMIN / SERVICE。")
    @PreAuthorize("hasAnyRole('ADMIN', 'SERVICE')")
    @PostMapping("/cases/from-conversation/{conversationId}")
    public ApiResponse<FeedbackCaseView> fromConversation(
            @Parameter(description = "会话 ID", example = "2f1c8b0e-1a2b-4c3d-9e8f-0123456789ab")
            @PathVariable String conversationId,
            @RequestBody(required = false) FeedbackCaseRequest request) {
        return ApiResponse.created(
                evaluationFeedbackService.createFromConversation(conversationId, request, currentOperator()));
    }

    @Operation(summary = "删除反馈案例",
            description = "按案例 ID 删除评估反馈案例。权限：ADMIN / SERVICE。")
    @PreAuthorize("hasAnyRole('ADMIN', 'SERVICE')")
    @DeleteMapping("/cases/{caseId}")
    public ApiResponse<Void> deleteCase(
            @Parameter(description = "反馈案例 ID") @PathVariable String caseId) {
        evaluationFeedbackService.delete(caseId);
        return ApiResponse.ok(null);
    }

    private String currentOperator() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof AuthPrincipal principal) {
            return principal.name();
        }
        return "evaluation-operator";
    }
}
