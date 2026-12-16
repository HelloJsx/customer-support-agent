package com.support.agent.security;

import java.util.Set;

/**
 * Authenticated caller identity stored in the Spring Security context.
 */
public record AuthPrincipal(String name, ClientType clientType, String customerNo, Set<String> roles) {

    public boolean hasRole(String role) {
        return roles.contains(role);
    }
}
