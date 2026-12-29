package com.support.agent.security;

import java.util.Optional;

/** Resolves a verified staff bearer token (local account or external SSO) to a staff principal. */
public interface StaffIdentityVerifier {

    Optional<AuthPrincipal> verify(String token);
}
