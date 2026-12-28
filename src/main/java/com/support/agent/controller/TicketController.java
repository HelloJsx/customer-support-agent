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

    @GetMapping
    public ApiResponse<PageResult<TicketResponse>> list(
            @RequestParam(required = false) TicketStatus status,
            @RequestParam(required = false) String customerNo,
            @RequestParam(defaultValue = "0") @Min(0) int page,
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

    @PreAuthorize("hasRole('CUSTOMER')")
    @GetMapping("/my")
    public ApiResponse<PageResult<TicketResponse>> myTickets(
            @RequestParam(required = false) TicketStatus status,
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        AuthPrincipal principal = currentPrincipal();
        if (principal == null) {
            throw new AccessDeniedException("未认证");
        }
        var pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        return ApiResponse.ok(PageResult.from(
                ticketService.list(status, requireCustomerNo(principal), pageable)));
    }

    @GetMapping("/stats")
    public ApiResponse<Map<String, Long>> stats() {
        return ApiResponse.ok(ticketService.statusCounts());
    }

    @GetMapping("/{ticketNo}")
    public ApiResponse<TicketDetailResponse> detail(@PathVariable String ticketNo) {
        Ticket ticket = ticketService.getByTicketNo(ticketNo);
        requireTicketAccess(ticket);
        return ApiResponse.ok(ticketService.detail(ticketNo));
    }

    @PreAuthorize("hasRole('CUSTOMER')")
    @GetMapping("/my/{ticketNo}")
    public ApiResponse<TicketDetailResponse> myTicketDetail(@PathVariable String ticketNo) {
        Ticket ticket = ticketService.getByTicketNo(ticketNo);
        requireTicketAccess(ticket);
        return ApiResponse.ok(ticketService.detail(ticketNo));
    }

    @PostMapping
    public ApiResponse<TicketResponse> create(@Valid @RequestBody CreateTicketRequest request) {
        return ApiResponse.created(TicketResponse.from(ticketService.createTicket(request)));
    }

    @PatchMapping("/{ticketNo}/status")
    public ApiResponse<TicketResponse> updateStatus(
            @PathVariable String ticketNo,
            @Valid @RequestBody UpdateTicketStatusRequest request) {
        return ApiResponse.ok(TicketResponse.from(ticketService.updateStatus(ticketNo, request)));
    }

    @GetMapping("/{ticketNo}/traces")
    public ApiResponse<List<AgentStepView>> traces(@PathVariable String ticketNo) {
        Ticket ticket = ticketService.getByTicketNo(ticketNo);
        requireTicketAccess(ticket);
        return ApiResponse.ok(agentTraceService.byTicket(ticket.getId()));
    }

    @PreAuthorize("hasAnyRole('AGENT', 'ADMIN')")
    @PostMapping("/{ticketNo}/takeover")
    public ApiResponse<TicketResponse> takeover(@PathVariable String ticketNo) {
        return ApiResponse.ok(TicketResponse.from(ticketService.takeover(ticketNo, currentOperator())));
    }

    @PreAuthorize("hasAnyRole('AGENT', 'ADMIN')")
    @PostMapping("/{ticketNo}/messages")
    public ApiResponse<MessageView> humanReply(
            @PathVariable String ticketNo,
            @Valid @RequestBody HumanReplyRequest request) {
        return ApiResponse.ok(ticketService.humanReply(ticketNo, currentOperator(), request.content()));
    }

    @PreAuthorize("hasAnyRole('AGENT', 'ADMIN')")
    @PostMapping("/{ticketNo}/release")
    public ApiResponse<TicketResponse> release(@PathVariable String ticketNo) {
        AuthPrincipal principal = currentPrincipal();
        if (principal != null && principal.hasRole("ADMIN")) {
            return ApiResponse.ok(TicketResponse.from(ticketService.forceRelease(ticketNo, currentOperator())));
        }
        return ApiResponse.ok(TicketResponse.from(ticketService.release(ticketNo, currentOperator())));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/{ticketNo}/force-release")
    public ApiResponse<TicketResponse> forceRelease(@PathVariable String ticketNo) {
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
