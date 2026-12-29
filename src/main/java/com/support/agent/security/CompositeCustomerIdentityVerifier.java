package com.support.agent.security;

import java.util.List;
import java.util.Optional;

public class CompositeCustomerIdentityVerifier implements CustomerIdentityVerifier {

    private final List<CustomerIdentityVerifier> delegates;

    public CompositeCustomerIdentityVerifier(List<CustomerIdentityVerifier> delegates) {
        this.delegates = delegates == null ? List.of() : List.copyOf(delegates);
    }

    @Override
    public Optional<AuthPrincipal> verify(String token) {
        for (CustomerIdentityVerifier delegate : delegates) {
            Optional<AuthPrincipal> principal = delegate.verify(token);
            if (principal.isPresent()) {
                return principal;
            }
        }
        return Optional.empty();
    }
}
