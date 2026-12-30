package com.support.agent.model.enums;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "审批动作类型")
public enum ApprovalActionType {
    @Schema(description = "退款") REFUND,
    @Schema(description = "订单修改") ORDER_UPDATE,
    @Schema(description = "数据删除") DATA_DELETION
}
