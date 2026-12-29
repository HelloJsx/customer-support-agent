package com.support.agent.security;

import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.util.StringUtils;

@RequiredArgsConstructor
public class LocalCustomerTokenVerifier implements CustomerIdentityVerifier {

    private final LocalJwtTokenService tokens;

    @Override
    public Optional<AuthPrincipal> verify(String token) {
        return tokens.decodeCustomerToken(token)
                .filter(jwt -> StringUtils.hasText(jwt.getSubject()))
                .map(jwt -> new AuthPrincipal(jwt.getSubject(), ClientType.CUSTOMER, jwt.getSubject(),
                        Set.of("CUSTOMER")));
    }
}
