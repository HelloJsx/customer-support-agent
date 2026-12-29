package com.support.agent.security;

import java.time.Instant;

public record IssuedToken(String token, String tokenType, Instant expiresAt, long expiresInSeconds) {

    public static final String BEARER = "Bearer";

    public IssuedToken(String token, Instant expiresAt, long expiresInSeconds) {
        this(token, BEARER, expiresAt, expiresInSeconds);
    }
}
