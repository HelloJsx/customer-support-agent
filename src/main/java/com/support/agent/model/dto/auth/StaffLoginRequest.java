package com.support.agent.model.dto.auth;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record StaffLoginRequest(
        @NotBlank(message = "username 不能为空")
        @Size(max = 64, message = "username 长度不能超过 64")
        String username,

        @NotBlank(message = "password 不能为空")
        @Size(max = 128, message = "password 长度不能超过 128")
        String password) {
}
