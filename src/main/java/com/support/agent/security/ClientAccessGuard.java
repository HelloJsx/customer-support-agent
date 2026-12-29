package com.support.agent.security;

import com.support.agent.common.exception.BusinessException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Enforces customer data isolation and resolves the effective customer identity. For CUSTOMER
 * tokens the customer number always comes from the verified token (request body/query values are
 * ignored); staff/service callers must pass an explicit customer number when acting on behalf of a
 * customer.
 */
@Component
public class ClientAccessGuard {

    public boolean isCustomer() {
        AuthPrincipal principal = currentPrincipal();
        return principal != null && principal.hasRole("CUSTOMER");
    }

    public void requireCustomerAccess(String customerNo) {
        AuthPrincipal principal = requirePrincipal();
        if (principal.hasRole("CUSTOMER")) {
            if (!StringUtils.hasText(principal.customerNo()) || !principal.customerNo().equals(customerNo)) {
                throw new AccessDeniedException("无权访问其他客户数据");
            }
        }
    }

    public String requireCurrentCustomerNo() {
        AuthPrincipal principal = requirePrincipal();
        if (!principal.hasRole("CUSTOMER") || !StringUtils.hasText(principal.customerNo())) {
            throw new AccessDeniedException("当前凭证未绑定客户身份");
        }
        return principal.customerNo();
    }

    public String requireStaffOperator() {
        AuthPrincipal principal = requirePrincipal();
        if (principal.hasRole("AGENT") || principal.hasRole("ADMIN") || principal.hasRole("SERVICE")) {
            return principal.name();
        }
        throw new AccessDeniedException("需要员工或服务身份");
    }

    /**
     * Resolves the customer number used for a customer-scoped operation. CUSTOMER tokens always
     * win over any explicit request value; staff/service callers must supply one explicitly.
     */
    public String resolveCustomerNo(String explicitCustomerNo) {
        AuthPrincipal principal = requirePrincipal();
        if (principal.hasRole("CUSTOMER")) {
            if (!StringUtils.hasText(principal.customerNo())) {
                throw new AccessDeniedException("当前客户令牌未绑定 customerNo");
            }
            return principal.customerNo();
        }
        if (!StringUtils.hasText(explicitCustomerNo)) {
            throw BusinessException.badRequest("customerNo 不能为空");
        }
        return explicitCustomerNo.trim();
    }

    private AuthPrincipal requirePrincipal() {
        AuthPrincipal principal = currentPrincipal();
        if (principal == null) {
            throw new AccessDeniedException("未认证");
        }
        return principal;
    }

    private AuthPrincipal currentPrincipal() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof AuthPrincipal principal) {
            return principal;
        }
        return null;
    }
}
