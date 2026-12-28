package com.support.agent.controller;

import com.support.agent.common.api.ApiResponse;
import com.support.agent.evaluation.EvaluationFeedbackService;
import com.support.agent.evaluation.EvaluationService;
import com.support.agent.model.dto.evaluation.EvaluationReport;
import com.support.agent.model.dto.evaluation.FeedbackCaseRequest;
import com.support.agent.model.dto.evaluation.FeedbackCaseView;
import com.support.agent.security.AuthPrincipal;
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

    @PreAuthorize("hasAnyRole('ADMIN', 'SERVICE')")
    @PostMapping("/run")
    public ApiResponse<EvaluationReport> run() {
        return ApiResponse.ok(evaluationService.run());
    }

    @PreAuthorize("hasAnyRole('ADMIN', 'SERVICE')")
    @GetMapping("/cases")
    public ApiResponse<List<FeedbackCaseView>> feedbackCases() {
        return ApiResponse.ok(evaluationFeedbackService.list());
    }

    @PreAuthorize("hasAnyRole('ADMIN', 'SERVICE')")
    @PostMapping("/cases/from-ticket/{ticketNo}")
    public ApiResponse<FeedbackCaseView> fromTicket(
            @PathVariable String ticketNo,
            @RequestBody(required = false) FeedbackCaseRequest request) {
        return ApiResponse.created(evaluationFeedbackService.createFromTicket(ticketNo, request, currentOperator()));
    }

    @PreAuthorize("hasAnyRole('ADMIN', 'SERVICE')")
    @PostMapping("/cases/from-conversation/{conversationId}")
    public ApiResponse<FeedbackCaseView> fromConversation(
            @PathVariable String conversationId,
            @RequestBody(required = false) FeedbackCaseRequest request) {
        return ApiResponse.created(
                evaluationFeedbackService.createFromConversation(conversationId, request, currentOperator()));
    }

    @PreAuthorize("hasAnyRole('ADMIN', 'SERVICE')")
    @DeleteMapping("/cases/{caseId}")
    public ApiResponse<Void> deleteCase(@PathVariable String caseId) {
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
