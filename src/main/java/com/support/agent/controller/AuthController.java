package com.support.agent.controller;

import com.support.agent.common.api.ApiResponse;
import com.support.agent.common.exception.BusinessException;
import com.support.agent.model.dto.auth.CustomerLoginRequest;
import com.support.agent.model.dto.auth.CustomerLoginResponse;
import com.support.agent.model.dto.auth.StaffLoginRequest;
import com.support.agent.model.dto.auth.StaffLoginResponse;
import com.support.agent.model.dto.auth.StaffMeResponse;
import com.support.agent.security.AuthPrincipal;
import com.support.agent.security.SecurityProperties;
import com.support.agent.service.CustomerAuthService;
import com.support.agent.service.StaffAuthService;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "Auth", description = "客户与员工登录")
@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
@Validated
public class AuthController {

    private final CustomerAuthService customerAuthService;
    private final StaffAuthService staffAuthService;
    private final SecurityProperties securityProperties;

    @PostMapping("/customer/login")
    public ApiResponse<CustomerLoginResponse> customerLogin(
            @Valid @RequestBody CustomerLoginRequest request) {
        requireLocalLogin(securityProperties.getCustomerAuth().getMode());
        return ApiResponse.ok(customerAuthService.login(request));
    }

    @PostMapping("/staff/login")
    public ApiResponse<StaffLoginResponse> staffLogin(
            @Valid @RequestBody StaffLoginRequest request) {
        requireLocalLogin(securityProperties.getStaffAuth().getMode());
        return ApiResponse.ok(staffAuthService.login(request));
    }

    @PreAuthorize("hasAnyRole('AGENT', 'ADMIN')")
    @GetMapping("/staff/me")
    public ApiResponse<StaffMeResponse> staffMe() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof AuthPrincipal principal)) {
            throw new AccessDeniedException("未认证");
        }
        return ApiResponse.ok(staffAuthService.describe(principal.name(), List.copyOf(principal.roles())));
    }

    private void requireLocalLogin(SecurityProperties.IdentityMode mode) {
        SecurityProperties.IdentityMode effective = mode == null
                ? SecurityProperties.IdentityMode.LOCAL : mode;
        if (!effective.includesLocal()) {
            throw BusinessException.notFound("本地登录未启用");
        }
    }
}
