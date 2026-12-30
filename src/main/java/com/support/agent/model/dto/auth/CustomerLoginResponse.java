package com.support.agent.model.dto.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;

@Schema(description = "客户登录响应")
public record CustomerLoginResponse(
        @Schema(description = "JWT 访问令牌，用于 Authorization: Bearer") String accessToken,
        @Schema(description = "令牌类型", example = "Bearer") String tokenType,
        @Schema(description = "有效期（秒）", example = "7200") long expiresInSeconds,
        @Schema(description = "过期时间（ISO-8601 UTC）") Instant expiresAt,
        @Schema(description = "客户号", example = "CUST-001") String customerNo,
        @Schema(description = "客户姓名", example = "张晓明") String name,
        @Schema(description = "角色列表", example = "[\"CUSTOMER\"]") List<String> roles) {
}
