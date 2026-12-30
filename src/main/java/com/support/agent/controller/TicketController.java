package com.support.agent.controller;

import com.support.agent.common.api.ApiResponse;
import com.support.agent.common.api.PageResult;
import com.support.agent.model.dto.chat.AgentStepView;
import com.support.agent.model.dto.chat.MessageView;
import com.support.agent.model.dto.ticket.CreateTicketRequest;
import com.support.agent.model.dto.ticket.HumanReplyRequest;
import com.support.agent.model.dto.ticket.TicketDetailResponse;
import com.support.agent.model.dto.ticket.TicketResponse;
import com.support.agent.model.dto.ticket.UpdateTicketStatusRequest;
import com.support.agent.model.entity.Ticket;
import com.support.agent.model.enums.TicketStatus;
import com.support.agent.security.AuthPrincipal;
import com.support.agent.service.AgentTraceService;
import com.support.agent.service.TicketService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.List;
import java.util.Map;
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
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "Tickets", description = "工单查询与人工处理")
@RestController
@RequestMapping("/api/v1/tickets")
@RequiredArgsConstructor
@Validated
public class TicketController {

    private final TicketService ticketService;
    private final AgentTraceService agentTraceService;

    @Operation(summary = "分页查询工单列表",
            description = "权限：CUSTOMER / AGENT / ADMIN / SERVICE。CUSTOMER 传入的 customerNo 会被忽略，"
                    + "强制只返回自身 customerNo 的工单；员工/服务调用可按 customerNo 过滤。")
    @GetMapping
    public ApiResponse<PageResult<TicketResponse>> list(
            @Parameter(description = "按工单状态过滤") @RequestParam(required = false) TicketStatus status,
            @Parameter(description = "按客户号过滤（仅员工/服务调用生效）", example = "CUST-001")
            @RequestParam(required = false) String customerNo,
            @Parameter(description = "页码，从 0 开始", example = "0")
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @Parameter(description = "每页大小，范围 1~100", example = "20")
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        AuthPrincipal principal = currentPrincipal();
        String effectiveCustomerNo = customerNo;
        if (principal != null && principal.hasRole("CUSTOMER")) {
            // Never trust client-supplied customerNo for customer credentials.
            effectiveCustomerNo = requireCustomerNo(principal);
        }
        var pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        return ApiResponse.ok(PageResult.from(ticketService.list(status, effectiveCustomerNo, pageable)));
    }

    @Operation(summary = "分页查询我的工单",
            description = "权限：仅 CUSTOMER。只返回登录 token 绑定客户号的工单，不支持 customerNo 过滤。")
    @PreAuthorize("hasRole('CUSTOMER')")
    @GetMapping("/my")
    public ApiResponse<PageResult<TicketResponse>> myTickets(
            @Parameter(description = "按工单状态过滤") @RequestParam(required = false) TicketStatus status,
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
                ticketService.list(status, requireCustomerNo(principal), pageable)));
    }

    @Operation(summary = "工单状态统计",
            description = "返回各工单状态对应的数量。权限：AGENT / ADMIN / SERVICE（CUSTOMER 不可访问）。")
    @GetMapping("/stats")
    public ApiResponse<Map<String, Long>> stats() {
        return ApiResponse.ok(ticketService.statusCounts());
    }

    @Operation(summary = "查询工单详情",
            description = "返回工单主体、消息、执行轨迹和审批记录。权限：CUSTOMER / AGENT / ADMIN / SERVICE；"
                    + "CUSTOMER 只能访问自身 customerNo 的工单，跨客户访问返回 40300。")
    @GetMapping("/{ticketNo}")
    public ApiResponse<TicketDetailResponse> detail(
            @Parameter(description = "工单号", example = "T20261224-123456") @PathVariable String ticketNo) {
        Ticket ticket = ticketService.getByTicketNo(ticketNo);
        requireTicketAccess(ticket);
        return ApiResponse.ok(ticketService.detail(ticketNo));
    }

    @Operation(summary = "查询我的工单详情",
            description = "权限：仅 CUSTOMER。返回登录 token 绑定客户的指定工单详情，跨客户访问返回 40300。")
    @PreAuthorize("hasRole('CUSTOMER')")
    @GetMapping("/my/{ticketNo}")
    public ApiResponse<TicketDetailResponse> myTicketDetail(
            @Parameter(description = "工单号", example = "T20261224-123456") @PathVariable String ticketNo) {
        Ticket ticket = ticketService.getByTicketNo(ticketNo);
        requireTicketAccess(ticket);
        return ApiResponse.ok(ticketService.detail(ticketNo));
    }

    @Operation(summary = "创建工单",
            description = "人工创建工单，成功时 message=created。权限：AGENT / ADMIN / SERVICE（CUSTOMER 不可调用）。")
    @PostMapping
    public ApiResponse<TicketResponse> create(@Valid @RequestBody CreateTicketRequest request) {
        return ApiResponse.created(TicketResponse.from(ticketService.createTicket(request)));
    }

    @Operation(summary = "更新工单状态",
            description = "更新工单状态、处理结论和负责人，状态变化会写入执行轨迹。"
                    + "权限：AGENT / ADMIN / SERVICE。非法状态流转返回 40900。")
    @PatchMapping("/{ticketNo}/status")
    public ApiResponse<TicketResponse> updateStatus(
            @Parameter(description = "工单号", example = "T20261224-123456") @PathVariable String ticketNo,
            @Valid @RequestBody UpdateTicketStatusRequest request) {
        return ApiResponse.ok(TicketResponse.from(ticketService.updateStatus(ticketNo, request)));
    }

    @Operation(summary = "查询工单执行轨迹",
            description = "返回工单的 Agent 执行步骤列表（含编号、Agent、动作、决策、耗时）。"
                    + "权限：CUSTOMER / AGENT / ADMIN / SERVICE；CUSTOMER 只能访问自身工单。")
    @GetMapping("/{ticketNo}/traces")
    public ApiResponse<List<AgentStepView>> traces(
            @Parameter(description = "工单号", example = "T20261224-123456") @PathVariable String ticketNo) {
        Ticket ticket = ticketService.getByTicketNo(ticketNo);
        requireTicketAccess(ticket);
        return ApiResponse.ok(agentTraceService.byTicket(ticket.getId()));
    }

    @Operation(summary = "人工接管工单",
            description = "将工单标记为人工接管；PENDING / ESCALATED 状态会流转为 IN_PROGRESS，"
                    + "已 RESOLVED / CLOSED 的工单返回 40900。权限：AGENT / ADMIN。")
    @PreAuthorize("hasAnyRole('AGENT', 'ADMIN')")
    @PostMapping("/{ticketNo}/takeover")
    public ApiResponse<TicketResponse> takeover(
            @Parameter(description = "工单号", example = "T20261224-123456") @PathVariable String ticketNo) {
        return ApiResponse.ok(TicketResponse.from(ticketService.takeover(ticketNo, currentOperator())));
    }

    @Operation(summary = "人工回复工单",
            description = "人工客服向工单回复消息并写入会话记忆，需先接管工单且只能由接管人回复，否则返回 40900。"
                    + "权限：AGENT / ADMIN。")
    @PreAuthorize("hasAnyRole('AGENT', 'ADMIN')")
    @PostMapping("/{ticketNo}/messages")
    public ApiResponse<MessageView> humanReply(
            @Parameter(description = "工单号", example = "T20261224-123456") @PathVariable String ticketNo,
            @Valid @RequestBody HumanReplyRequest request) {
        return ApiResponse.ok(ticketService.humanReply(ticketNo, currentOperator(), request.content()));
    }

    @Operation(summary = "释放人工接管",
            description = "释放当前人工接管；AGENT 只能释放自己接管的工单，ADMIN 调用等同强制释放。"
                    + "工单未接管或由他人接管时返回 40900。权限：AGENT / ADMIN。")
    @PreAuthorize("hasAnyRole('AGENT', 'ADMIN')")
    @PostMapping("/{ticketNo}/release")
    public ApiResponse<TicketResponse> release(
            @Parameter(description = "工单号", example = "T20261224-123456") @PathVariable String ticketNo) {
        AuthPrincipal principal = currentPrincipal();
        if (principal != null && principal.hasRole("ADMIN")) {
            return ApiResponse.ok(TicketResponse.from(ticketService.forceRelease(ticketNo, currentOperator())));
        }
        return ApiResponse.ok(TicketResponse.from(ticketService.release(ticketNo, currentOperator())));
    }

    @Operation(summary = "强制释放人工接管",
            description = "忽略当前接管人直接释放人工接管。权限：仅 ADMIN。工单未接管时返回 40900。")
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/{ticketNo}/force-release")
    public ApiResponse<TicketResponse> forceRelease(
            @Parameter(description = "工单号", example = "T20261224-123456") @PathVariable String ticketNo) {
        return ApiResponse.ok(TicketResponse.from(ticketService.forceRelease(ticketNo, currentOperator())));
    }

    private AuthPrincipal currentPrincipal() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof AuthPrincipal principal) {
            return principal;
        }
        return null;
    }

    private String currentOperator() {
        AuthPrincipal principal = currentPrincipal();
        return principal != null ? principal.name() : "human-agent";
    }

    private String requireCustomerNo(AuthPrincipal principal) {
        if (!StringUtils.hasText(principal.customerNo())) {
            throw new AccessDeniedException("当前客户凭证未绑定 customerNo");
        }
        return principal.customerNo();
    }

    private void requireTicketAccess(Ticket ticket) {
        AuthPrincipal principal = currentPrincipal();
        if (principal != null && principal.hasRole("CUSTOMER")
                && !requireCustomerNo(principal).equals(ticket.getCustomerNo())) {
            throw new AccessDeniedException("无权访问其他客户数据");
        }
    }
}
