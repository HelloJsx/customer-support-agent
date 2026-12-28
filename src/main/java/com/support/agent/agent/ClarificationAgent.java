package com.support.agent.agent;

import com.support.agent.model.enums.AgentType;
import org.springframework.stereotype.Component;

/**
 * Handles {@code UNKNOWN} intent with a clarification reply instead of guessing a knowledge answer
 * or escalating to a human without the customer asking for one.
 */
@Component
public class ClarificationAgent implements SupportAgent {

    @Override
    public AgentResponse handle(AgentContext context) {
        return AgentResponse.builder()
                .agent(AgentType.UNKNOWN)
                .content("抱歉，我暂时没有完全理解您的诉求。请补充更多信息，例如：查询订单物流、申请退款或退货、咨询售后政策。"
                        + "如需人工协助，请回复“转人工”。")
                .build();
    }
}
