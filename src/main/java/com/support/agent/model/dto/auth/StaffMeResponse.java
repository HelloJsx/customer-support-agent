package com.support.agent.model.dto.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

@Schema(description = "当前员工身份")
public record StaffMeResponse(
        @Schema(description = "员工账号", example = "staff-admin") String username,
        @Schema(description = "员工显示名", example = "平台管理员") String displayName,
        @Schema(description = "角色列表", example = "[\"ADMIN\"]") List<String> roles) {
}
