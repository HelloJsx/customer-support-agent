package com.support.agent.model.dto.ticket;

import com.support.agent.model.dto.approval.ApprovalView;
import com.support.agent.model.dto.chat.AgentStepView;
import com.support.agent.model.dto.chat.MessageView;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

@Schema(description = "工单详情")
public record TicketDetailResponse(
        @Schema(description = "工单主体信息") TicketResponse ticket,
        @Schema(description = "工单消息列表") List<MessageView> messages,
        @Schema(description = "Agent 执行轨迹") List<AgentStepView> traces,
        @Schema(description = "关联审批单列表") List<ApprovalView> approvals) {
}
