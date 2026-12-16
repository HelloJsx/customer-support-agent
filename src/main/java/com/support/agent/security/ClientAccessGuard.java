package com.support.agent.security;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Enforces customer data isolation for CUSTOMER role API clients.
 */
@Component
public class ClientAccessGuard {

    public void requireCustomerAccess(String customerNo) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof AuthPrincipal principal)) {
            throw new AccessDeniedException("未认证");
        }
        if (principal.hasRole("CUSTOMER")) {
            if (!StringUtils.hasText(principal.customerNo()) || !principal.customerNo().equals(customerNo)) {
                throw new AccessDeniedException("无权访问其他客户数据");
            }
        }
    }
}
