package com.support.agent.model.dto.refund;

import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;

@Schema(description = "退款资格校验结果")
public record RefundEligibilityView(
        @Schema(description = "是否符合退款条件") boolean eligible,
        @Schema(description = "不符合原因或说明") String reason,
        @Schema(description = "最大可退金额", example = "399.00") BigDecimal maxAmount) {
}
