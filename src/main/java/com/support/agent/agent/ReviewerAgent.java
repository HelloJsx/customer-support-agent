package com.support.agent.agent;

import com.support.agent.config.PromptLoader;
import com.support.agent.model.dto.chat.Citation;
import com.support.agent.model.enums.Intent;
import com.support.agent.service.LlmClient;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Deterministic guardrail layer applied to every agent answer before it reaches the user. When an
 * LLM is configured, detected violations can be sent back for a bounded revision round before the
 * deterministic guards run as the final fallback.
 *
 * <p>Refund execution claims are validated against server-confirmed facts (agents can never
 * execute refunds), regardless of intent or {@code requiresApproval}. Knowledge citations are
 * checked for no-answer contradictions and out-of-range reference markers.</p>
 */
@Component
@RequiredArgsConstructor
public class ReviewerAgent {

    private static final List<Pattern> REFUND_EXECUTION_PATTERNS = List.of(
            Pattern.compile("(?:已经|已)(?:为您|帮您|替您)?(?:办理|完成|执行)?退款(?!申请)"),
            Pattern.compile("(?<!没)(?<!未)退款(?:已经|已)?(?:完成|成功)(?!后)"),
            Pattern.compile("(?:款项|钱款|金额|退款|钱|资金)(?:已经|已)(?:原路|全额)?"
                    + "(?:退回|退还|退至|退到|到账|入账)"),
            Pattern.compile("(?:已经|已)(?:为您|帮您|替您)?退了"),
            Pattern.compile("(?:已经|已)(?:原路|全额)?退(?:回|还)(?:到|至)?(?:您的)?"
                    + "(?:账户|帐户|银行卡|支付账户|余额)"),
            Pattern.compile("(?:已经|已)(?:原路|全额)退(?:回|还)"),
            Pattern.compile("(?:已经|已)(?:退|退还)(?:给|至|到)(?:您|你)"),
            Pattern.compile("(?:已经|已)(?:为您|帮您)?办理(?:了)?退款"),
            Pattern.compile("(?:已经|已)(?:执行|完成)(?:了)?(?:退款|操作)"),
            Pattern.compile("(?:已经|已)到账"),
            Pattern.compile("(?:退款|操作)(?:已经|已)执行"));

    private static final Pattern CITATION_MARKER = Pattern.compile("\\[(\\d{1,3})]");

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
        if (!refundExecutedConfirmed(draft) && claimsRefundExecuted(content)) {
            return Optional.of("退款回复不得声称已退款或退款成功，必须说明退款属于敏感操作、需人工审批后才能执行");
        }
        boolean knowledgeContext = context.hasIntent(Intent.KNOWLEDGE) || !draft.citations().isEmpty();
        if (knowledgeContext) {
            if (claimsNoKnowledge(content) && !draft.citations().isEmpty()) {
                return Optional.of("回答声称知识库暂无相关资料，不应附带引用，请明确说明未检索到资料或建议转人工");
            }
            if (hasOutOfRangeCitation(content, draft.citations().size())) {
                return Optional.of("知识回答的引用编号超出检索资料范围，请仅引用已提供的资料编号");
            }
        }
        if (context.hasIntent(Intent.KNOWLEDGE) && draft.citations().isEmpty()
                && !content.contains("转人工")) {
            return Optional.of("知识类回答缺少引用或转人工提示，请明确说明暂未检索到资料并建议转人工");
        }
        return Optional.empty();
    }

    public Optional<String> revise(AgentContext context, AgentResponse draft, String feedback) {
        String slotHint = StringUtils.hasText(context.getLastOrderNo())
                ? "\n\n会话最近订单号：" + context.getLastOrderNo()
                : "";
        String instruction = "用户问题：\n" + context.getUserMessage()
                + "\n\n需要审查的草稿回复：\n" + (draft.content() == null ? "" : draft.content())
                + "\n\n审查意见：\n" + feedback
                + slotHint
                + "\n\n请根据审查意见改写回复，只输出最终发给客户的文本。";
        return llmClient.complete("REVIEWER", promptLoader.get("reviewer"),
                List.of(dev.langchain4j.data.message.UserMessage.from(instruction)));
    }

    public AgentResponse review(AgentContext context, AgentResponse draft) {
        String content = draft.content();
        List<Citation> citations = draft.citations();
        if (!StringUtils.hasText(content)) {
            content = "抱歉，暂时无法生成回复，请补充更多信息或回复“转人工”由人工客服协助。";
        }

        if (!refundExecutedConfirmed(draft) && claimsRefundExecuted(content)) {
            content = draft.requiresApproval() && StringUtils.hasText(draft.approvalNo())
                    ? "退款申请尚未执行，已为您提交退款草稿（审批单号：" + draft.approvalNo()
                            + "），必须经过人工审批通过后才会处理，请耐心等待。"
                    : "退款申请尚未执行。退款属于敏感操作，必须经过人工审批后才能处理。";
        }

        boolean knowledgeContext = context.hasIntent(Intent.KNOWLEDGE) || !citations.isEmpty();
        if (knowledgeContext) {
            if (claimsNoKnowledge(content)) {
                citations = List.of();
            }
            content = stripOutOfRangeCitations(content, citations.size());
        }

        if (context.hasIntent(Intent.KNOWLEDGE) && citations.isEmpty()
                && !content.contains("转人工")) {
            content = content + "\n\n（知识库暂无直接匹配的资料，建议转人工客服确认。）";
        }

        return AgentResponse.builder()
                .agent(draft.agent())
                .content(content)
                .citations(citations)
                .requiresApproval(draft.requiresApproval())
                .approvalNo(draft.approvalNo())
                .refundNo(draft.refundNo())
                .toolsUsed(draft.toolsUsed())
                .guardrailFacts(draft.guardrailFacts())
                .pendingClarification(draft.pendingClarification())
                .pendingRefundAmount(draft.pendingRefundAmount())
                .build();
    }

    private boolean refundExecutedConfirmed(AgentResponse draft) {
        return draft.guardrailFacts() != null && draft.guardrailFacts().refundExecuted();
    }

    public static boolean claimsRefundExecuted(String content) {
        if (!StringUtils.hasText(content)) {
            return false;
        }
        for (Pattern pattern : REFUND_EXECUTION_PATTERNS) {
            if (pattern.matcher(content).find()) {
                return true;
            }
        }
        return false;
    }

    private boolean claimsNoKnowledge(String content) {
        return KnowledgeAnswerText.claimsNoKnowledge(content);
    }

    private boolean hasOutOfRangeCitation(String content, int citationCount) {
        Matcher matcher = CITATION_MARKER.matcher(content);
        while (matcher.find()) {
            int index = Integer.parseInt(matcher.group(1));
            if (index < 1 || index > citationCount) {
                return true;
            }
        }
        return false;
    }

    private String stripOutOfRangeCitations(String content, int citationCount) {
        Matcher matcher = CITATION_MARKER.matcher(content);
        StringBuffer sanitized = new StringBuffer();
        while (matcher.find()) {
            int index = Integer.parseInt(matcher.group(1));
            if (index < 1 || index > citationCount) {
                matcher.appendReplacement(sanitized, "");
            } else {
                matcher.appendReplacement(sanitized, Matcher.quoteReplacement(matcher.group()));
            }
        }
        matcher.appendTail(sanitized);
        return sanitized.toString();
    }
}
