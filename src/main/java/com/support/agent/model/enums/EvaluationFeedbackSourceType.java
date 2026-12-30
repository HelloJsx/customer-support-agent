package com.support.agent.model.enums;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "反馈案例来源类型")
public enum EvaluationFeedbackSourceType {
    @Schema(description = "人工纠正") HUMAN_CORRECTION,
    @Schema(description = "客户投诉") COMPLAINT,
    @Schema(description = "点踩") THUMBS_DOWN
}
