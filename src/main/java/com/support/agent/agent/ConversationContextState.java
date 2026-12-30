package com.support.agent.agent;

import com.support.agent.model.enums.Intent;
import com.support.agent.model.enums.PendingClarification;
import java.math.BigDecimal;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;

/**
 * Structured per-conversation slots used for multi-turn understanding. Kept separate from raw chat
 * memory so routing and agents can rely on deterministic state instead of parsing transcripts.
 * {@code turnSeq} is the monotonic conversation turn sequence that last committed these slots;
 * older turns must not overwrite newer slots.
 */
public record ConversationContextState(
        String lastOrderNo,
        Intent lastIntent,
        PendingClarification pendingClarification,
        BigDecimal pendingRefundAmount,
        Map<Intent, String> activeTicketIdByDomain,
        long turnSeq) {

    public ConversationContextState {
        EnumMap<Intent, String> copy = new EnumMap<>(Intent.class);
        if (activeTicketIdByDomain != null) {
            activeTicketIdByDomain.forEach((intent, ticketId) -> {
                if (intent != null && ticketId != null) {
                    copy.put(intent, ticketId);
                }
            });
        }
        activeTicketIdByDomain = Collections.unmodifiableMap(copy);
    }

    public static ConversationContextState empty() {
        return new ConversationContextState(null, null, null, null, Map.of(), 0L);
    }

    public ConversationContextState withLastOrderNo(String orderNo) {
        return new ConversationContextState(orderNo, lastIntent, pendingClarification,
                pendingRefundAmount, activeTicketIdByDomain, turnSeq);
    }

    public ConversationContextState withLastIntent(Intent intent) {
        return new ConversationContextState(lastOrderNo, intent, pendingClarification,
                pendingRefundAmount, activeTicketIdByDomain, turnSeq);
    }

    public ConversationContextState withPendingClarification(PendingClarification clarification) {
        return new ConversationContextState(lastOrderNo, lastIntent, clarification,
                pendingRefundAmount, activeTicketIdByDomain, turnSeq);
    }

    public ConversationContextState withPendingRefundAmount(BigDecimal amount) {
        return new ConversationContextState(lastOrderNo, lastIntent, pendingClarification,
                amount, activeTicketIdByDomain, turnSeq);
    }

    public ConversationContextState withActiveTicket(Intent domain, String ticketId) {
        EnumMap<Intent, String> next = new EnumMap<>(Intent.class);
        next.putAll(activeTicketIdByDomain);
        if (domain != null && ticketId != null) {
            next.put(domain, ticketId);
        }
        return new ConversationContextState(lastOrderNo, lastIntent, pendingClarification,
                pendingRefundAmount, next, turnSeq);
    }

    public ConversationContextState withTurnSeq(long seq) {
        return new ConversationContextState(lastOrderNo, lastIntent, pendingClarification,
                pendingRefundAmount, activeTicketIdByDomain, seq);
    }
}
