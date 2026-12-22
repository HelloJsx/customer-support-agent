package com.support.agent.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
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
 * Stateless credential filter supporting both service-to-service and API clients.
 *
 * <p>Service calls present {@code X-Service-Key}. External/API calls present {@code X-API-Key} or
 * {@code Authorization: Bearer <key>}. Invalid or missing credentials leave the request
 * unauthenticated so the authorization rules produce a uniform 401.
 */
public class ClientAuthenticationFilter extends OncePerRequestFilter {

    public static final String API_KEY_HEADER = "X-API-Key";
    public static final String SERVICE_KEY_HEADER = "X-Service-Key";
    private static final String BEARER_PREFIX = "Bearer ";

    private static final Logger log = LoggerFactory.getLogger(ClientAuthenticationFilter.class);

    private final ClientCredentialRegistry registry;

    public ClientAuthenticationFilter(ClientCredentialRegistry registry) {
        this.registry = registry;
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
                            credential -> setAuthentication(request, credential, ClientType.SERVICE),
                            () -> log.debug("Rejected request with invalid service credential"));
            return;
        }

        String apiKey = resolveApiKey(request);
        if (StringUtils.hasText(apiKey)) {
            registry.findApiClient(apiKey)
                    .ifPresentOrElse(
                            credential -> setAuthentication(request, credential, ClientType.API),
                            () -> log.debug("Rejected request with invalid API credential"));
        }
    }

    private String resolveApiKey(HttpServletRequest request) {
        String apiKey = request.getHeader(API_KEY_HEADER);
        if (StringUtils.hasText(apiKey)) {
            return apiKey;
        }
        String authorization = request.getHeader("Authorization");
        if (StringUtils.hasText(authorization) && authorization.startsWith(BEARER_PREFIX)) {
            return authorization.substring(BEARER_PREFIX.length()).trim();
        }
        return null;
    }

    private void setAuthentication(
            HttpServletRequest request, SecurityProperties.ClientCredential credential, ClientType clientType) {
        List<String> configuredRoles = credential.getRoles() == null ? List.of() : credential.getRoles();
        Set<String> roles = new LinkedHashSet<>();
        Set<GrantedAuthority> authorities = new LinkedHashSet<>();
        configuredRoles.stream()
                .filter(StringUtils::hasText)
                .map(role -> role.trim().toUpperCase(Locale.ROOT))
                .map(role -> role.startsWith("ROLE_") ? role.substring("ROLE_".length()) : role)
                .forEach(role -> {
                    roles.add(role);
                    authorities.add(new SimpleGrantedAuthority("ROLE_" + role));
                });

        String customerNo = StringUtils.hasText(credential.getCustomerNo()) ? credential.getCustomerNo().trim() : null;
        AuthPrincipal principal = new AuthPrincipal(credential.getName().trim(), clientType, customerNo, Set.copyOf(roles));
        UsernamePasswordAuthenticationToken authentication =
                UsernamePasswordAuthenticationToken.authenticated(principal, null, authorities);
        authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }
}
