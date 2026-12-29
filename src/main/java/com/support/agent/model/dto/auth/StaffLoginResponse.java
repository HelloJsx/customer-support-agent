package com.support.agent.model.dto.auth;

import java.time.Instant;
import java.util.List;

public record StaffLoginResponse(
        String accessToken,
        String tokenType,
        long expiresInSeconds,
        Instant expiresAt,
        String username,
        String displayName,
        List<String> roles) {
}
