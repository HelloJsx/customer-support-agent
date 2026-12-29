package com.support.agent.security;

import java.util.Optional;

/** Resolves a verified customer bearer token to a customer principal. */
public interface CustomerIdentityVerifier {

    Optional<AuthPrincipal> verify(String token);
}
