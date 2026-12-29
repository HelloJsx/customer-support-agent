package com.support.agent.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Stateless credential filter supporting service keys, staff/customer tokens and API-key
 * integration clients.
 *
 * <p>{@code X-Service-Key} authenticates internal services. {@code Authorization: Bearer <token>}
 * is first verified as a customer or staff JWT, then falls back to configured API keys (for
 * AGENT/ADMIN integrations). {@code X-API-Key} only accepts non-CUSTOMER API clients; customer
 * access always requires a login-issued token. Invalid or missing credentials leave the request
 * unauthenticated so authorization rules produce a uniform 401.</p>
 */
public class ClientAuthenticationFilter extends OncePerRequestFilter {

    public static final String API_KEY_HEADER = "X-API-Key";
    public static final String SERVICE_KEY_HEADER = "X-Service-Key";
    private static final String BEARER_PREFIX = "Bearer ";

    private static final Logger log = LoggerFactory.getLogger(ClientAuthenticationFilter.class);

    private final ClientCredentialRegistry registry;
    private final CustomerIdentityVerifier customerIdentityVerifier;
    private final StaffIdentityVerifier staffIdentityVerifier;

    public ClientAuthenticationFilter(ClientCredentialRegistry registry,
                                      CustomerIdentityVerifier customerIdentityVerifier,
                                      StaffIdentityVerifier staffIdentityVerifier) {
        this.registry = registry;
        this.customerIdentityVerifier = customerIdentityVerifier;
        this.staffIdentityVerifier = staffIdentityVerifier;
    }

    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        // Re-authenticate async dispatches (e.g. SSE completion) so stateless security still passes.
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        if (SecurityContextHolder.getContext().getAuthentication() == null) {
            authenticate(request);
        }
        filterChain.doFilter(request, response);
    }

    private void authenticate(HttpServletRequest request) {
        String serviceKey = request.getHeader(SERVICE_KEY_HEADER);
        if (StringUtils.hasText(serviceKey)) {
            registry.findServiceClient(serviceKey)
                    .ifPresentOrElse(
                            credential -> setCredentialAuthentication(request, credential, ClientType.SERVICE),
                            () -> log.debug("Rejected request with invalid service credential"));
            return;
        }

        String apiKey = request.getHeader(API_KEY_HEADER);
        if (StringUtils.hasText(apiKey)) {
            authenticateApiKey(request, apiKey);
            return;
        }

        String bearer = resolveBearer(request);
        if (!StringUtils.hasText(bearer)) {
            return;
        }
        Optional<AuthPrincipal> customer = customerIdentityVerifier.verify(bearer);
        if (customer.isPresent()) {
            setPrincipalAuthentication(request, customer.get());
            return;
        }
        Optional<AuthPrincipal> staff = staffIdentityVerifier.verify(bearer);
        if (staff.isPresent()) {
            setPrincipalAuthentication(request, staff.get());
            return;
        }
        // Backward-compatible integration path for AGENT/ADMIN raw API keys sent as Bearer.
        authenticateApiKey(request, bearer);
    }

    private void authenticateApiKey(HttpServletRequest request, String apiKey) {
        registry.findApiClient(apiKey).ifPresentOrElse(
                credential -> setCredentialAuthentication(request, credential, ClientType.API),
                () -> log.debug("Rejected request with invalid API credential"));
    }

    private String resolveBearer(HttpServletRequest request) {
        String authorization = request.getHeader("Authorization");
        if (StringUtils.hasText(authorization) && authorization.startsWith(BEARER_PREFIX)) {
            return authorization.substring(BEARER_PREFIX.length()).trim();
        }
        return null;
    }

    private void setCredentialAuthentication(
            HttpServletRequest request, SecurityProperties.ClientCredential credential, ClientType clientType) {
        Set<String> roles = normalizeRoles(credential.getRoles());
        String customerNo = StringUtils.hasText(credential.getCustomerNo()) ? credential.getCustomerNo().trim() : null;
        AuthPrincipal principal = new AuthPrincipal(
                StringUtils.hasText(credential.getName()) ? credential.getName().trim() : clientType.name(),
                clientType, customerNo, Set.copyOf(roles));
        setAuthentication(request, principal, roles);
    }

    private void setPrincipalAuthentication(HttpServletRequest request, AuthPrincipal principal) {
        Set<String> roles = normalizeRoles(principal.roles());
        if (roles.isEmpty()) {
            return;
        }
        setAuthentication(request, principal, roles);
    }

    private void setAuthentication(HttpServletRequest request, AuthPrincipal principal, Set<String> roles) {
        Set<GrantedAuthority> authorities = new LinkedHashSet<>();
        for (String role : roles) {
            authorities.add(new SimpleGrantedAuthority("ROLE_" + role));
        }
        UsernamePasswordAuthenticationToken authentication =
                UsernamePasswordAuthenticationToken.authenticated(principal, null, authorities);
        authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    private Set<String> normalizeRoles(List<String> configuredRoles) {
        Set<String> roles = new LinkedHashSet<>();
        if (configuredRoles == null) {
            return roles;
        }
        for (String role : configuredRoles) {
            if (!StringUtils.hasText(role)) {
                continue;
            }
            String normalized = role.trim().toUpperCase(Locale.ROOT);
            if (normalized.startsWith("ROLE_")) {
                normalized = normalized.substring("ROLE_".length());
            }
            if (StringUtils.hasText(normalized)) {
                roles.add(normalized);
            }
        }
        return roles;
    }

    private Set<String> normalizeRoles(Set<String> configuredRoles) {
        return normalizeRoles(configuredRoles == null ? null : List.copyOf(configuredRoles));
    }
}
