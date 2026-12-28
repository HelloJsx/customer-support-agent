package com.support.agent.tool;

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
 * {@link #bindTo(String, UUID, String)} captures the authenticated customer, ticket and
 * conversation server-side so the LLM can only choose the order number and reason.
 */
@Component
@RequiredArgsConstructor
public class RefundTool {

    private final RefundService refundService;

    public BoundRefundTool bindTo(String customerNo, UUID ticketId, String conversationId) {
        return new BoundRefundTool(refundService, customerNo, ticketId, conversationId);
    }

    @RequiredArgsConstructor
    public static class BoundRefundTool {

        private final RefundService refundService;
        private final String customerNo;
        private final UUID ticketId;
        private final String conversationId;
        private final AtomicReference<RefundEligibilityView> lastEligibility = new AtomicReference<>();
        private final AtomicReference<RefundDraftView> lastDraft = new AtomicReference<>();

        @Tool(name = "checkRefundEligibility", value = "判断订单是否满足退款条件，返回是否可退、原因和最大可退金额。")
        public RefundEligibilityView checkRefundEligibility(
                @P("订单号，例如 ORD-2026001") String orderNo) {
            RefundEligibilityView eligibility = refundService.checkEligibility(orderNo, customerNo);
            lastEligibility.set(eligibility);
            return eligibility;
        }

        @Tool(name = "draftRefund", value = "创建退款草稿并发起人工审批（默认按可退上限全额退款）。该工具不会直接执行退款。")
        public synchronized RefundDraftView draftRefund(
                @P("订单号，例如 ORD-2026001") String orderNo,
                @P("退款原因") String reason) {
            RefundDraftView draft = refundService.createDraft(
                    orderNo, customerNo, reason, ticketId, conversationId);
            lastDraft.set(draft);
            return draft;
        }

        @Tool(name = "draftPartialRefund",
                value = "按指定金额创建部分退款草稿并发起人工审批；金额由服务端校验不得超过可退上限。该工具不会直接执行退款。")
        public synchronized RefundDraftView draftPartialRefund(
                @P("订单号，例如 ORD-2026001") String orderNo,
                @P("退款原因") String reason,
                @P("本次退款金额（元），必须大于 0 且不超过可退上限") BigDecimal amount) {
            RefundDraftView draft = refundService.createDraft(
                    orderNo, customerNo, reason, ticketId, conversationId, amount);
            lastDraft.set(draft);
            return draft;
        }

        public RefundDraftView lastDraft() {
            return lastDraft.get();
        }

        public RefundEligibilityView lastEligibility() {
            return lastEligibility.get();
        }
    }
}
