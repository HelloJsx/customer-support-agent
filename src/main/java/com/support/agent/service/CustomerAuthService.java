package com.support.agent.service;

import com.support.agent.common.exception.BusinessException;
import com.support.agent.common.exception.ErrorCode;
import com.support.agent.model.dto.auth.CustomerLoginRequest;
import com.support.agent.model.dto.auth.CustomerLoginResponse;
import com.support.agent.model.entity.Customer;
import com.support.agent.repository.CustomerRepository;
import com.support.agent.security.IssuedToken;
import com.support.agent.security.LocalJwtTokenService;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
@RequiredArgsConstructor
public class CustomerAuthService {

    private final CustomerRepository customerRepository;
    private final PasswordEncoder passwordEncoder;
    private final LocalJwtTokenService tokens;

    public CustomerLoginResponse login(CustomerLoginRequest request) {
        if (!tokens.customerLoginAvailable()) {
            throw new BusinessException(ErrorCode.AUTH_UNAVAILABLE, "认证服务未配置客户令牌签名密钥");
        }
        String customerNo = request.customerNo() == null ? "" : request.customerNo().trim();
        Customer customer = customerRepository.findByCustomerNo(customerNo).orElse(null);
        if (customer == null || !StringUtils.hasText(customer.getPasswordHash())
                || !passwordEncoder.matches(request.password(), customer.getPasswordHash())) {
            throw new BusinessException(ErrorCode.UNAUTHENTICATED, "账号或密码错误");
        }
        IssuedToken token = tokens.issueCustomerToken(customer.getCustomerNo(), customer.getName());
        return new CustomerLoginResponse(
                token.token(),
                token.tokenType(),
                token.expiresInSeconds(),
                token.expiresAt(),
                customer.getCustomerNo(),
                customer.getName(),
                List.of("CUSTOMER"));
    }
}
