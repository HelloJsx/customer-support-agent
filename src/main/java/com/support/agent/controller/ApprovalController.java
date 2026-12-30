package com.support.agent.controller;

import com.support.agent.common.api.ApiResponse;
import com.support.agent.common.api.PageResult;
import com.support.agent.model.dto.approval.ApprovalDecisionRequest;
import com.support.agent.model.dto.approval.ApprovalView;
import com.support.agent.model.enums.ApprovalStatus;
import com.support.agent.security.AuthPrincipal;
import com.support.agent.service.ApprovalService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.util.StringUtils;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "Approvals", description = "敏感操作人工审批")
@RestController
@RequestMapping("/api/v1/approvals")
@RequiredArgsConstructor
@Validated
public class ApprovalController {

    private final ApprovalService approvalService;

    @Operation(summary = "分页查询审批列表",
            description = "权限：CUSTOMER / AGENT / ADMIN / SERVICE。CUSTOMER 只能看到自身客户号相关的审批；"
                    + "员工/服务调用返回全量审批，可按状态过滤。")
    @GetMapping
    public ApiResponse<PageResult<ApprovalView>> list(
            @Parameter(description = "按审批状态过滤") @RequestParam(required = false) ApprovalStatus status,
            @Parameter(description = "页码，从 0 开始", example = "0")
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @Parameter(description = "每页大小，范围 1~100", example = "20")
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        var pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        AuthPrincipal principal = currentPrincipal();
        if (principal != null && principal.hasRole("CUSTOMER")) {
            return ApiResponse.ok(PageResult.from(
                    approvalService.listForCustomer(requireCustomerNo(principal), status, pageable)));
        }
        return ApiResponse.ok(PageResult.from(approvalService.list(status, pageable)));
    }

    @Operation(summary = "分页查询我的审批",
            description = "权限：仅 CUSTOMER。只返回登录 token 绑定客户号的审批单。")
    @PreAuthorize("hasRole('CUSTOMER')")
    @GetMapping("/my")
    public ApiResponse<PageResult<ApprovalView>> myApprovals(
            @Parameter(description = "按审批状态过滤") @RequestParam(required = false) ApprovalStatus status,
            @Parameter(description = "页码，从 0 开始", example = "0")
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @Parameter(description = "每页大小，范围 1~100", example = "20")
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        AuthPrincipal principal = currentPrincipal();
        if (principal == null) {
            throw new AccessDeniedException("未认证");
        }
        var pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        return ApiResponse.ok(PageResult.from(
                approvalService.listForCustomer(requireCustomerNo(principal), status, pageable)));
    }

    @Operation(summary = "查询审批详情",
            description = "权限：CUSTOMER / AGENT / ADMIN / SERVICE；CUSTOMER 只能查看自身客户号的审批单。")
    @GetMapping("/{approvalNo}")
    public ApiResponse<ApprovalView> get(
            @Parameter(description = "审批单号", example = "AP20261224-654321") @PathVariable String approvalNo) {
        AuthPrincipal principal = currentPrincipal();
        if (principal != null && principal.hasRole("CUSTOMER")) {
            return ApiResponse.ok(approvalService.getForCustomer(approvalNo, requireCustomerNo(principal)));
        }
        return ApiResponse.ok(approvalService.get(approvalNo));
    }

    @Operation(summary = "查询我的审批详情",
            description = "权限：仅 CUSTOMER。只返回登录 token 绑定客户号的审批单，跨客户访问返回 40300。")
    @PreAuthorize("hasRole('CUSTOMER')")
    @GetMapping("/my/{approvalNo}")
    public ApiResponse<ApprovalView> myApproval(
            @Parameter(description = "审批单号", example = "AP20261224-654321") @PathVariable String approvalNo) {
        AuthPrincipal principal = currentPrincipal();
        if (principal == null) {
            throw new AccessDeniedException("未认证");
        }
        return ApiResponse.ok(approvalService.getForCustomer(approvalNo, requireCustomerNo(principal)));
    }

    @Operation(summary = "审批决策（通过/驳回）",
            description = "权限：仅 ADMIN。审批通过后执行对应状态流转（如退款单 APPROVED、订单 REFUNDING、工单 RESOLVED），"
                    + "驳回则退款单 REJECTED、工单 IN_PROGRESS；审批单已决策时返回 40900，"
                    + "审批载荷校验不通过时按失败关闭处理。")
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/{approvalNo}/decision")
    public ApiResponse<ApprovalView> decide(
            @Parameter(description = "审批单号", example = "AP20261224-654321") @PathVariable String approvalNo,
            @Valid @RequestBody ApprovalDecisionRequest request) {
        return ApiResponse.ok(approvalService.decide(approvalNo, request));
    }

    private AuthPrincipal currentPrincipal() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof AuthPrincipal principal) {
            return principal;
        }
        return null;
    }

    private String requireCustomerNo(AuthPrincipal principal) {
        if (!StringUtils.hasText(principal.customerNo())) {
            throw new AccessDeniedException("当前客户凭证未绑定 customerNo");
        }
        return principal.customerNo();
    }
}
