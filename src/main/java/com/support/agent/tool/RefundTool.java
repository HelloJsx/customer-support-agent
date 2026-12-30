package com.support.agent.tool;

import com.support.agent.agent.RefundRequestAnalyzer;
import com.support.agent.agent.RefundRequestAnalyzer.AmountState;
import com.support.agent.agent.RefundRequestAnalyzer.RefundDirective;
import com.support.agent.common.exception.RefundRejectionException;
import com.support.agent.model.dto.refund.RefundDraftView;
import com.support.agent.model.dto.refund.RefundEligibilityView;
import com.support.agent.service.RefundService;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Refund tools. {@code draftRefund} only creates a pending approval; it never executes a refund.
 * {@link #bindTo(String, UUID, String, RefundDirective)} captures the authenticated customer,
 * ticket, conversation and the server-side parsed {@link RefundDirective} so the LLM cannot turn
 * a partial or explicit-amount refund into a full refund, nor invent an amount the user did not
 * state.
 */
@Component
@RequiredArgsConstructor
public class RefundTool {

    private final RefundService refundService;

    public BoundRefundTool bindTo(String customerNo, UUID ticketId, String conversationId,
                                  RefundDirective directive) {
        return new BoundRefundTool(refundService, customerNo, ticketId, conversationId, directive);
    }

    @RequiredArgsConstructor
    public static class BoundRefundTool {

        private final RefundService refundService;
        private final String customerNo;
        private final UUID ticketId;
        private final String conversationId;
        private final RefundDirective directive;
        private final AtomicReference<RefundEligibilityView> lastEligibility = new AtomicReference<>();
        private final AtomicReference<RefundDraftView> lastDraft = new AtomicReference<>();

        @Tool(name = "checkRefundEligibility", value = "判断订单是否满足退款条件，返回是否可退、原因和最大可退金额。")
        public RefundEligibilityView checkRefundEligibility(
                @P("订单号，例如 ORD-2026001") String orderNo) {
            RefundEligibilityView eligibility = refundService.checkEligibility(orderNo, customerNo);
            lastEligibility.set(eligibility);
            return eligibility;
        }

        @Tool(name = "draftRefund", value = "创建退款草稿并发起人工审批（用户明确要求全额退款时使用，按可退上限全额退款）。该工具不会直接执行退款。")
        public synchronized RefundDraftView draftRefund(
                @P("订单号，例如 ORD-2026001") String orderNo,
                @P("退款原因") String reason) {
            BigDecimal explicitAmount = explicitAmount();
            RefundDraftView draft = explicitAmount == null
                    ? refundService.createDraft(orderNo, customerNo, reason, ticketId, conversationId)
                    : refundService.createDraft(
                            orderNo, customerNo, reason, ticketId, conversationId, explicitAmount);
            lastDraft.set(draft);
            return draft;
        }

        @Tool(name = "draftPartialRefund",
                value = "按用户明确指定的金额创建部分退款草稿并发起人工审批；金额由服务端校验不得超过可退上限。该工具不会直接执行退款。")
        public synchronized RefundDraftView draftPartialRefund(
                @P("订单号，例如 ORD-2026001") String orderNo,
                @P("退款原因") String reason,
                @P("本次退款金额（元），必须与用户明确提出的金额一致且不超过可退上限") BigDecimal amount) {
            if (directive == null || directive.amountState() != AmountState.EXPLICIT
                    || directive.amount() == null) {
                throw RefundRejectionException.ineligible("用户未明确指定退款金额，不能创建部分退款草稿");
            }
            if (amount == null || amount.compareTo(directive.amount()) != 0) {
                throw RefundRejectionException.ineligible("退款金额必须与用户明确提出的金额一致");
            }
            RefundDraftView draft = refundService.createDraft(
                    orderNo, customerNo, reason, ticketId, conversationId, directive.amount());
            lastDraft.set(draft);
            return draft;
        }

        private BigDecimal explicitAmount() {
            if (directive == null) {
                return null;
            }
            if (directive.needsAmountClarification()) {
                throw RefundRejectionException.ineligible("缺少明确的退款金额，需先向用户确认");
            }
            return directive.amountState() == AmountState.EXPLICIT ? directive.amount() : null;
        }

        public RefundDraftView lastDraft() {
            return lastDraft.get();
        }

        public RefundEligibilityView lastEligibility() {
            return lastEligibility.get();
        }
    }
}
