package com.support.agent.security;

import java.util.List;
import java.util.Optional;

public class CompositeStaffIdentityVerifier implements StaffIdentityVerifier {

    private final List<StaffIdentityVerifier> delegates;

    public CompositeStaffIdentityVerifier(List<StaffIdentityVerifier> delegates) {
        this.delegates = delegates == null ? List.of() : List.copyOf(delegates);
    }

    @Override
    public Optional<AuthPrincipal> verify(String token) {
        for (StaffIdentityVerifier delegate : delegates) {
            Optional<AuthPrincipal> principal = delegate.verify(token);
            if (principal.isPresent()) {
                return principal;
            }
        }
        return Optional.empty();
    }
}
