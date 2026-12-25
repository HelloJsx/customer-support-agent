package com.support.agent.agent;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import lombok.Builder;

/**
 * Server-confirmed business facts for the current turn. The reviewer validates user-facing claims
 * against these facts instead of relying on intent or keyword heuristics alone.
 */
@Builder
public record GuardrailFacts(
        boolean refundDraftCreated,
        String refundDraftNo,
        String approvalNo,
        BigDecimal refundAmount,
        boolean refundExecuted,
        List<String> confirmedOrderNos) {

    public GuardrailFacts {
        confirmedOrderNos = confirmedOrderNos == null ? List.of() : List.copyOf(confirmedOrderNos);
    }

    public static GuardrailFacts none() {
        return new GuardrailFacts(false, null, null, null, false, List.of());
    }

    /**
     * Agents can only create refund drafts; they never execute refunds. {@code refundExecuted}
     * therefore stays false in the agent pipeline.
     */
    public static GuardrailFacts refundDraft(String refundNo, String approvalNo, BigDecimal amount) {
        return GuardrailFacts.builder()
                .refundDraftCreated(true)
                .refundDraftNo(refundNo)
                .approvalNo(approvalNo)
                .refundAmount(amount)
                .refundExecuted(false)
                .build();
    }

    public static GuardrailFacts orderConfirmed(String orderNo) {
        return GuardrailFacts.builder()
                .confirmedOrderNos(List.of(orderNo))
                .build();
    }

    public GuardrailFacts merge(GuardrailFacts other) {
        if (other == null) {
            return this;
        }
        LinkedHashSet<String> orders = new LinkedHashSet<>(confirmedOrderNos);
        orders.addAll(other.confirmedOrderNos);
        return GuardrailFacts.builder()
                .refundDraftCreated(refundDraftCreated || other.refundDraftCreated)
                .refundDraftNo(refundDraftNo != null ? refundDraftNo : other.refundDraftNo)
                .approvalNo(approvalNo != null ? approvalNo : other.approvalNo)
                .refundAmount(refundAmount != null ? refundAmount : other.refundAmount)
                .refundExecuted(refundExecuted || other.refundExecuted)
                .confirmedOrderNos(new ArrayList<>(orders))
                .build();
    }
}
