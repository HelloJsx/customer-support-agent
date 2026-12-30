package com.support.agent.model.enums;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "意图分类")
public enum Intent {
    @Schema(description = "知识咨询") KNOWLEDGE,
    @Schema(description = "订单查询") ORDER,
    @Schema(description = "退款申请") REFUND,
    @Schema(description = "转人工处理") ESCALATION,
    @Schema(description = "无法识别") UNKNOWN
}
