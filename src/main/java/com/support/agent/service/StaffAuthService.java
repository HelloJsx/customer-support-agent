package com.support.agent.service;

import com.support.agent.common.exception.BusinessException;
import com.support.agent.common.exception.ErrorCode;
import com.support.agent.model.dto.auth.StaffLoginRequest;
import com.support.agent.model.dto.auth.StaffLoginResponse;
import com.support.agent.model.dto.auth.StaffMeResponse;
import com.support.agent.model.entity.StaffAccount;
import com.support.agent.repository.StaffAccountRepository;
import com.support.agent.security.IssuedToken;
import com.support.agent.security.LocalJwtTokenService;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
@RequiredArgsConstructor
public class StaffAuthService {

    private final StaffAccountRepository staffAccountRepository;
    private final PasswordEncoder passwordEncoder;
    private final LocalJwtTokenService tokens;

    public StaffLoginResponse login(StaffLoginRequest request) {
        if (!tokens.staffLoginAvailable()) {
            throw new BusinessException(ErrorCode.AUTH_UNAVAILABLE, "认证服务未配置员工令牌签名密钥");
        }
        String username = request.username() == null ? "" : request.username().trim();
        StaffAccount account = staffAccountRepository.findByUsernameAndEnabledTrue(username).orElse(null);
        if (account == null
                || !StringUtils.hasText(account.getPasswordHash())
                || !passwordEncoder.matches(request.password(), account.getPasswordHash())
                || !LocalJwtTokenService.isStaffRole(normalizeRole(account.getRole()))) {
            throw new BusinessException(ErrorCode.UNAUTHENTICATED, "账号或密码错误");
        }
        String role = normalizeRole(account.getRole());
        IssuedToken token = tokens.issueStaffToken(account.getUsername(), account.getDisplayName(), role);
        return new StaffLoginResponse(
                token.token(),
                token.tokenType(),
                token.expiresInSeconds(),
                token.expiresAt(),
                account.getUsername(),
                account.getDisplayName(),
                List.of(role));
    }

    public StaffMeResponse describe(String username, List<String> roles) {
        String displayName = staffAccountRepository.findByUsername(username)
                .map(StaffAccount::getDisplayName)
                .orElse(username);
        return new StaffMeResponse(username, displayName, roles == null ? List.of() : List.copyOf(roles));
    }

    private String normalizeRole(String role) {
        if (!StringUtils.hasText(role)) {
            return "";
        }
        String normalized = role.trim().toUpperCase(java.util.Locale.ROOT);
        return normalized.startsWith("ROLE_") ? normalized.substring("ROLE_".length()) : normalized;
    }
}
