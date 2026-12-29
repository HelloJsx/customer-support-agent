package com.support.agent.model.dto.auth;

import java.time.Instant;
import java.util.List;

public record CustomerLoginResponse(
        String accessToken,
        String tokenType,
        long expiresInSeconds,
        Instant expiresAt,
        String customerNo,
        String name,
        List<String> roles) {
}
