package com.support.agent.security;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.util.StringUtils;

/**
 * Verifies a staff token issued by an external SSO/OIDC provider. Roles are mapped from the
 * configured claim to local AGENT/ADMIN roles; tokens with no usable role are rejected.
 */
@RequiredArgsConstructor
public class SsoStaffTokenVerifier implements StaffIdentityVerifier {

    private final JwtDecoder decoder;
    private final SecurityProperties properties;

    @Override
    public Optional<AuthPrincipal> verify(String token) {
        if (decoder == null || !StringUtils.hasText(token)) {
            return Optional.empty();
        }
        String expectedAudience = properties.getSso().getStaffAudience();
        if (!StringUtils.hasText(expectedAudience)) {
            return Optional.empty();
        }
        try {
            Jwt jwt = decoder.decode(token);
            if (jwt.getAudience() == null || !jwt.getAudience().contains(expectedAudience)) {
                return Optional.empty();
            }
            Set<String> roles = mapRoles(jwt);
            if (roles.isEmpty()) {
                return Optional.empty();
            }
            String username = username(jwt);
            if (!StringUtils.hasText(username)) {
                return Optional.empty();
            }
            return Optional.of(new AuthPrincipal(username, ClientType.STAFF, null, Set.copyOf(roles)));
        } catch (JwtException | IllegalArgumentException ex) {
            return Optional.empty();
        }
    }

    private String username(Jwt jwt) {
        String configured = jwt.getClaimAsString(properties.getSso().getStaffUsernameClaim());
        if (StringUtils.hasText(configured)) {
            return configured.trim();
        }
        return StringUtils.hasText(jwt.getSubject()) ? jwt.getSubject().trim() : null;
    }

    private Set<String> mapRoles(Jwt jwt) {
        Object raw = jwt.getClaims().get(properties.getSso().getStaffRolesClaim());
        List<String> rawRoles = new ArrayList<>();
        if (raw instanceof Collection<?> collection) {
            collection.stream()
                    .filter(item -> item != null && StringUtils.hasText(item.toString()))
                    .map(item -> item.toString().trim())
                    .forEach(rawRoles::add);
        } else if (raw instanceof String text && StringUtils.hasText(text)) {
            for (String part : text.split("[,\\s]+")) {
                if (StringUtils.hasText(part)) {
                    rawRoles.add(part.trim());
                }
            }
        }
        Set<String> mapped = new LinkedHashSet<>();
        for (String rawRole : rawRoles) {
            String role = mapRole(rawRole);
            if (LocalJwtTokenService.isStaffRole(role)) {
                mapped.add(role);
            }
        }
        return mapped;
    }

    private String mapRole(String rawRole) {
        SecurityProperties.Sso sso = properties.getSso();
        String mapped = sso.getStaffRoleMapping().get(rawRole);
        if (mapped == null) {
            mapped = sso.getStaffRoleMapping().get(rawRole.toUpperCase(Locale.ROOT));
        }
        String value = mapped == null ? rawRole : mapped;
        String normalized = value.trim().toUpperCase(Locale.ROOT);
        if (normalized.startsWith("ROLE_")) {
            normalized = normalized.substring("ROLE_".length());
        }
        return normalized;
    }
}
