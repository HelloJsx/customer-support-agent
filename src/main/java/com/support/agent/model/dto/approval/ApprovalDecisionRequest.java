package com.support.agent.model.dto.approval;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

@Schema(description = "审批决策请求")
public record ApprovalDecisionRequest(
        @Schema(description = "是否通过：true 通过，false 驳回", example = "true")
        @NotNull(message = "approved 不能为空") Boolean approved,

        @Schema(description = "决策人", example = "staff-admin")
        @NotBlank(message = "decidedBy 不能为空")
        @Size(max = 64) String decidedBy,

        @Schema(description = "审批备注", example = "符合七天无理由退款政策")
        @Size(max = 500) String comment) {
}
