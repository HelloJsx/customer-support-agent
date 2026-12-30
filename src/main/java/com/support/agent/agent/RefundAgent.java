package com.support.agent.agent;

import com.support.agent.agent.RefundRequestAnalyzer.AmountState;
import com.support.agent.agent.RefundRequestAnalyzer.Kind;
import com.support.agent.agent.RefundRequestAnalyzer.RefundDirective;
import com.support.agent.agent.loop.ToolInvocationCollector;
import com.support.agent.agent.loop.ToolLoopService;
import com.support.agent.agent.loop.ToolLoopService.ToolLoopResult;
import com.support.agent.common.exception.BusinessException;
import com.support.agent.common.exception.RefundRejectionException;
import com.support.agent.common.util.OrderNumbers;
import com.support.agent.config.AgentProperties;
import com.support.agent.config.PromptLoader;
import com.support.agent.model.dto.refund.RefundDraftView;
import com.support.agent.model.dto.refund.RefundEligibilityView;
import com.support.agent.model.enums.AgentType;
import com.support.agent.model.enums.PendingClarification;
import com.support.agent.model.enums.RefundStatus;
import com.support.agent.service.RefundService;
import com.support.agent.tool.RefundTool;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Creates refund drafts only. Execution is gated by a human approval, so the agent can never move
 * money on its own.
 */
@Component
@RequiredArgsConstructor
public class RefundAgent implements SupportAgent {

    private static final String PARTIAL_AMOUNT_CLARIFICATION =
            "请提供具体的部分退款金额（例如：部分退款 50 元，金额最多保留两位小数）。";

    private final RefundService refundService;
    private final RefundTool refundTool;
    private final ToolLoopService toolLoopService;
    private final PromptLoader promptLoader;
    private final AgentProperties agentProperties;

    @Override
    public AgentResponse handle(AgentContext context) {
        RefundDirective directive = RefundRequestAnalyzer.analyze(
                context.getUserMessage(), context.getPendingClarification(),
                context.getPendingRefundAmount());
        if (!directive.isRefund()) {
            return nonRefundReply(directive.kind());
        }
        // Amount clarification and format errors never reach the model: the deterministic path
        // decides whether the user's amount is usable before any draft can be created.
        if (!directive.needsAmountClarification()
                && agentProperties.isToolLoopEnabled() && toolLoopService.isAvailable()) {
            Optional<AgentResponse> agentic = toolLoopRefund(context, directive);
            if (agentic.isPresent()) {
                return agentic.get();
            }
        }
        return deterministicRefund(context, directive);
    }

    private Optional<AgentResponse> toolLoopRefund(AgentContext context, RefundDirective directive) {
        RefundTool.BoundRefundTool bound = refundTool.bindTo(
                context.getCustomerNo(), context.getTicketId(), context.getConversationId(), directive);
        Optional<ToolLoopResult> agentic = toolLoopService.run(
                withSlotHint(promptLoader.get("refund-agentic"), context), context, bound);
        if (agentic.isEmpty()) {
            return Optional.empty();
        }

        RefundDraftView draft = bound.lastDraft();
        if (draft != null) {
            boolean pending = draft.status() == RefundStatus.PENDING_APPROVAL;
            String content = agentic.get().answer();
            if (isDuplicateDraft(draft) && !content.contains(draft.message())) {
                content = duplicateContent(draft);
            }
            return Optional.of(AgentResponse.builder()
                    .agent(AgentType.REFUND)
                    .content(content)
                    .requiresApproval(pending)
                    .approvalNo(draft.approvalNo())
                    .refundNo(draft.refundNo())
                    .toolsUsed(agentic.get().toolsUsed())
                    .guardrailFacts(GuardrailFacts.refundDraft(
                            draft.refundNo(), draft.approvalNo(), draft.amount())
                            .merge(GuardrailFacts.orderConfirmed(draft.orderNo())))
                    .build());
        }

        // No draft was created: only accept the agentic answer when eligibility was actually
        // checked and denied (e.g. cancelled order). Otherwise fall back to the deterministic path
        // so an eligible refund always produces a real draft and human approval request.
        RefundEligibilityView eligibility = bound.lastEligibility();
        if (eligibility != null && !eligibility.eligible()) {
            return Optional.of(AgentResponse.builder()
                    .agent(AgentType.REFUND)
                    .content(agentic.get().answer())
                    .requiresApproval(false)
                    .toolsUsed(agentic.get().toolsUsed())
                    .build());
        }
        return Optional.empty();
    }

    private AgentResponse nonRefundReply(Kind kind) {
        String content = switch (kind) {
            case EXCHANGE -> "换货申请需要人工审核，当前暂不支持自助创建换货申请，本次未创建退款申请。"
                    + "请回复“转人工”由人工客服为您处理。";
            case REPAIR -> "好的，按您的要求不办理退款，本次未创建退款申请。"
                    + "维修需要人工客服安排检测，请回复“转人工”由人工客服为您处理。";
            case COMPENSATION -> "补偿申请需要人工审核处理，本次未创建退款申请。"
                    + "请回复“转人工”由人工客服为您处理。";
            case NEGATED_REFUND -> "好的，不会为您申请退款，本次未创建退款申请。如后续需要退款或有其他问题，请随时告知。";
            case POLICY_QUESTION -> "本次未创建退款申请。如需了解退款政策，请发送“退款政策是什么”查询，"
                    + "或回复“转人工”由人工客服为您解答。";
            default -> "本次未创建退款申请，请补充具体诉求。";
        };
        return AgentResponse.builder()
                .agent(AgentType.REFUND)
                .content(content)
                .build();
    }

    private AgentResponse deterministicRefund(AgentContext context, RefundDirective directive) {
        Optional<String> orderNo = OrderNumbers.extract(context.getUserMessage())
                .or(() -> Optional.ofNullable(context.getLastOrderNo()).filter(StringUtils::hasText));
        if (orderNo.isEmpty()) {
            if (directive.needsAmountClarification()) {
                return amountClarification(directive, null);
            }
            boolean explicitAmount = directive.amountState() == AmountState.EXPLICIT;
            return AgentResponse.builder()
                    .agent(AgentType.REFUND)
                    .content(explicitAmount
                            ? "请提供需要退款的订单号（形如 ORD-2026001），我将按退款金额 "
                            + formatAmount(directive.amount()) + " 元为您校验退款资格。"
                            : "请提供需要退款的订单号（形如 ORD-2026001），我先为您判断退款资格。")
                    .pendingClarification(PendingClarification.AWAITING_REFUND_ORDER_NO)
                    .pendingRefundAmount(explicitAmount ? directive.amount() : null)
                    .build();
        }

        String number = orderNo.get();
        RefundEligibilityView eligibility;
        long eligibilityStarted = System.currentTimeMillis();
        try {
            eligibility = refundService.checkEligibility(number, context.getCustomerNo());
        } catch (BusinessException ex) {
            captureTool(context, "checkRefundEligibility", number, ex.getMessage(),
                    System.currentTimeMillis() - eligibilityStarted);
            return businessRejection(number, ex);
        }
        long eligibilityLatency = System.currentTimeMillis() - eligibilityStarted;
        if (!eligibility.eligible()) {
            captureTool(context, "checkRefundEligibility", number,
                    "eligible=false, reason=" + eligibility.reason(), eligibilityLatency);
            return AgentResponse.builder()
                    .agent(AgentType.REFUND)
                    .content("订单 " + number + " 暂不支持退款：" + eligibility.reason()
                            + "。如仍有疑问，可回复“转人工”由人工客服进一步处理。")
                    .toolsUsed(List.of("checkRefundEligibility(" + number + ")"))
                    .build();
        }
        captureTool(context, "checkRefundEligibility", number,
                "eligible=true, reason=" + eligibility.reason(), eligibilityLatency);

        if (directive.needsAmountClarification()) {
            return amountClarification(directive, number);
        }

        BigDecimal requestedAmount = directive.amountState() == AmountState.EXPLICIT
                ? directive.amount() : null;
        String reason = (requestedAmount == null ? "用户申请退款：" : "用户申请部分退款：")
                + context.getUserMessage();
        RefundDraftView draft;
        long draftStarted = System.currentTimeMillis();
        try {
            draft = requestedAmount == null
                    ? refundService.createDraft(
                            number,
                            context.getCustomerNo(),
                            reason,
                            context.getTicketId(),
                            context.getConversationId())
                    : refundService.createDraft(
                            number,
                            context.getCustomerNo(),
                            reason,
                            context.getTicketId(),
                            context.getConversationId(),
                            requestedAmount);
        } catch (BusinessException ex) {
            captureTool(context, "draftRefund", number, ex.getMessage(),
                    System.currentTimeMillis() - draftStarted);
            // Only expected business rejections become text replies. Ticket state / write
            // exceptions must propagate so the transaction rolls back instead of committing
            // partially written refund or approval rows.
            if (isBusinessRejection(ex)) {
                return businessRejection(number, ex);
            }
            throw ex;
        }
        captureTool(context, "draftRefund", number,
                draft.refundNo() + ":" + draft.status(), System.currentTimeMillis() - draftStarted);

        boolean pending = draft.status() == RefundStatus.PENDING_APPROVAL;
        String content;
        if (isDuplicateDraft(draft)) {
            content = duplicateContent(draft);
        } else if (pending) {
            content = "已为您创建退款草稿，退款金额 " + draft.amount() + " 元。\n"
                    + "审批单号：" + draft.approvalNo() + "\n"
                    + "退款属于敏感操作，需人工审批通过后才会执行，请耐心等待。";
        } else {
            content = draft.message();
        }

        return AgentResponse.builder()
                .agent(AgentType.REFUND)
                .content(content)
                .requiresApproval(pending)
                .approvalNo(draft.approvalNo())
                .refundNo(draft.refundNo())
                .toolsUsed(List.of(
                        "checkRefundEligibility(" + number + ")",
                        "draftRefund(" + number + ")"))
                .guardrailFacts(GuardrailFacts.refundDraft(
                        draft.refundNo(), draft.approvalNo(), draft.amount())
                        .merge(GuardrailFacts.orderConfirmed(draft.orderNo())))
                .build();
    }

    private AgentResponse amountClarification(RefundDirective directive, String orderNo) {
        String content = switch (directive.amountState()) {
            case MISSING -> PARTIAL_AMOUNT_CLARIFICATION;
            case INVALID_PRECISION -> "退款金额最多保留两位小数，请提供具体的退款金额（例如：30 元）。";
            case INVALID_MULTIPLE -> "检测到多个退款金额，请提供具体的退款金额（只能填写一个明确金额）。";
            case INVALID_FORMAT -> "无法识别退款金额，请提供具体的退款金额（例如：退款 30 元）。";
            default -> PARTIAL_AMOUNT_CLARIFICATION;
        };
        AgentResponse.AgentResponseBuilder builder = AgentResponse.builder()
                .agent(AgentType.REFUND)
                .content(content)
                .pendingClarification(PendingClarification.AWAITING_REFUND_AMOUNT);
        if (orderNo != null) {
            builder.toolsUsed(List.of("checkRefundEligibility(" + orderNo + ")"));
        }
        return builder.build();
    }

    private String formatAmount(BigDecimal amount) {
        return amount.stripTrailingZeros().toPlainString();
    }

    private void captureTool(AgentContext context, String name, String args, String result, long latencyMs) {
        context.captureToolInvocations(List.of(
                ToolInvocationCollector.invocation(name, args, result, latencyMs, context.getIntent())));
    }

    private boolean isDuplicateDraft(RefundDraftView draft) {
        return StringUtils.hasText(draft.message()) && draft.message().contains("已有退款申请");
    }

    private String duplicateContent(RefundDraftView draft) {
        StringBuilder content = new StringBuilder(draft.message());
        if (draft.amount() != null) {
            content.append(" 当前申请金额：")
                    .append(draft.amount().setScale(2, RoundingMode.HALF_UP))
                    .append(" 元。");
        }
        if (StringUtils.hasText(draft.approvalNo())) {
            content.append(" 审批单号：").append(draft.approvalNo());
        }
        content.append("，当前状态：").append(draft.status()).append("。");
        return content.toString();
    }

    private String withSlotHint(String prompt, AgentContext context) {
        if (!StringUtils.hasText(context.getLastOrderNo())) {
            return prompt;
        }
        return prompt + "\n\n会话最近订单号：" + context.getLastOrderNo();
    }

    private boolean isBusinessRejection(BusinessException ex) {
        return ex instanceof RefundRejectionException;
    }

    private AgentResponse businessRejection(String number, BusinessException ex) {
        return AgentResponse.builder()
                .agent(AgentType.REFUND)
                .content(ex.getMessage() + "。请核对订单号后重试，或回复“转人工”由人工客服协助。")
                .toolsUsed(List.of("checkRefundEligibility(" + number + ")"))
                .build();
    }
}
