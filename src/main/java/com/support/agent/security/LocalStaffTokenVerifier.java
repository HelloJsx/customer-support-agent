package com.support.agent.security;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.util.StringUtils;

@RequiredArgsConstructor
public class LocalStaffTokenVerifier implements StaffIdentityVerifier {

    private final LocalJwtTokenService tokens;

    @Override
    public Optional<AuthPrincipal> verify(String token) {
        return tokens.decodeStaffToken(token)
                .filter(jwt -> StringUtils.hasText(jwt.getSubject()))
                .flatMap(jwt -> {
                    List<String> roles = LocalJwtTokenService.roles(jwt).orElse(List.of());
                    Set<String> staffRoles = new LinkedHashSet<>();
                    for (String role : roles) {
                        if (LocalJwtTokenService.isStaffRole(role)) {
                            staffRoles.add(role);
                        }
                    }
                    if (staffRoles.isEmpty()) {
                        return Optional.empty();
                    }
                    return Optional.of(new AuthPrincipal(jwt.getSubject(), ClientType.STAFF, null,
                            Set.copyOf(staffRoles)));
                });
    }
}
