package com.support.agent.model.dto.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;

@Schema(description = "员工登录响应")
public record StaffLoginResponse(
        @Schema(description = "JWT 访问令牌，用于 Authorization: Bearer") String accessToken,
        @Schema(description = "令牌类型", example = "Bearer") String tokenType,
        @Schema(description = "有效期（秒）", example = "28800") long expiresInSeconds,
        @Schema(description = "过期时间（ISO-8601 UTC）") Instant expiresAt,
        @Schema(description = "员工账号", example = "staff-admin") String username,
        @Schema(description = "员工显示名", example = "平台管理员") String displayName,
        @Schema(description = "角色列表", example = "[\"ADMIN\"]") List<String> roles) {
}
