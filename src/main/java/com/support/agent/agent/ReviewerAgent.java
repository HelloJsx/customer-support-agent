package com.support.agent.agent;

import com.support.agent.config.PromptLoader;
import com.support.agent.model.enums.Intent;
import com.support.agent.service.LlmClient;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Deterministic guardrail layer applied to every agent answer before it reaches the user. When an
 * LLM is configured, detected violations can be sent back for a bounded revision round before the
 * deterministic guards run as the final fallback.
 */
@Component
@RequiredArgsConstructor
public class ReviewerAgent {

    private final LlmClient llmClient;
    private final PromptLoader promptLoader;

    public boolean canRevise() {
        return llmClient.available();
    }

    public Optional<String> violation(AgentContext context, AgentResponse draft) {
        String content = draft.content();
        if (!StringUtils.hasText(content)) {
            return Optional.of("回复内容为空，请生成安全、保守且能帮助用户的回复");
        }
        if (context.getIntent() == Intent.REFUND && !draft.requiresApproval()
                && claimsRefundExecuted(content)) {
            return Optional.of("退款回复不得声称已退款或退款成功，必须说明退款属于敏感操作、需人工审批后才能执行");
        }
        if (context.getIntent() == Intent.KNOWLEDGE && draft.citations().isEmpty()
                && !content.contains("转人工")) {
            return Optional.of("知识类回答缺少引用或转人工提示，请明确说明暂未检索到资料并建议转人工");
        }
        return Optional.empty();
    }

    public Optional<String> revise(AgentContext context, AgentResponse draft, String feedback) {
        String instruction = "用户问题：\n" + context.getUserMessage()
                + "\n\n需要审查的草稿回复：\n" + (draft.content() == null ? "" : draft.content())
                + "\n\n审查意见：\n" + feedback
                + "\n\n请根据审查意见改写回复，只输出最终发给客户的文本。";
        return llmClient.complete("REVIEWER", promptLoader.get("reviewer"),
                List.of(dev.langchain4j.data.message.UserMessage.from(instruction)));
    }

    public AgentResponse review(AgentContext context, AgentResponse draft) {
        String content = draft.content();
        if (!StringUtils.hasText(content)) {
            content = "抱歉，暂时无法生成回复，请补充更多信息或回复“转人工”由人工客服协助。";
        }

        if (context.getIntent() == Intent.REFUND && !draft.requiresApproval()
                && claimsRefundExecuted(content)) {
            content = "退款申请尚未执行。退款属于敏感操作，必须经过人工审批后才能处理。";
        }

        if (context.getIntent() == Intent.KNOWLEDGE && draft.citations().isEmpty()
                && !content.contains("转人工")) {
            content = content + "\n\n（知识库暂无直接匹配的资料，建议转人工客服确认。）";
        }

        return AgentResponse.builder()
                .agent(draft.agent())
                .content(content)
                .citations(draft.citations())
                .requiresApproval(draft.requiresApproval())
                .approvalNo(draft.approvalNo())
                .refundNo(draft.refundNo())
                .toolsUsed(draft.toolsUsed())
                .build();
    }

    private boolean claimsRefundExecuted(String content) {
        String text = content.toLowerCase(Locale.ROOT);
        return text.contains("已退款") || text.contains("退款成功") || text.contains("已完成退款");
    }
}
