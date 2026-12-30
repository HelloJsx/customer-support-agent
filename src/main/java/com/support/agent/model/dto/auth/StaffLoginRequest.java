package com.support.agent.model.dto.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

@Schema(description = "员工登录请求")
public record StaffLoginRequest(
        @Schema(description = "员工账号（local profile 演示账号：staff-agent / staff-admin）", example = "staff-admin")
        @NotBlank(message = "username 不能为空")
        @Size(max = 64, message = "username 长度不能超过 64")
        String username,

        @Schema(description = "登录密码（local profile 演示密码为 demo123456）", example = "demo123456")
        @NotBlank(message = "password 不能为空")
        @Size(max = 128, message = "password 长度不能超过 128")
        String password) {
}
