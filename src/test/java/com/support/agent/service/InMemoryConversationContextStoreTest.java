package com.support.agent.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.support.agent.agent.ConversationContextState;
import com.support.agent.model.enums.Intent;
import com.support.agent.model.enums.PendingClarification;
import org.junit.jupiter.api.Test;

class InMemoryConversationContextStoreTest {

    private final InMemoryConversationContextStore store = new InMemoryConversationContextStore();

    @Test
    void returnsEmptyStateForUnknownConversation() {
        assertThat(store.get("unknown")).isEqualTo(ConversationContextState.empty());
    }

    @Test
    void savesRetrievesAndClearsState() {
        ConversationContextState state = ConversationContextState.empty()
                .withLastOrderNo("ORD-2026001")
                .withLastIntent(Intent.ORDER)
                .withPendingClarification(PendingClarification.AWAITING_REFUND_ORDER_NO)
                .withActiveTicket(Intent.ORDER, "ticket-1");

        store.save("conv-1", state);

        ConversationContextState loaded = store.get("conv-1");
        assertThat(loaded.lastOrderNo()).isEqualTo("ORD-2026001");
        assertThat(loaded.lastIntent()).isEqualTo(Intent.ORDER);
        assertThat(loaded.pendingClarification()).isEqualTo(PendingClarification.AWAITING_REFUND_ORDER_NO);
        assertThat(loaded.activeTicketIdByDomain()).containsEntry(Intent.ORDER, "ticket-1");

        store.clear("conv-1");
        assertThat(store.get("conv-1")).isEqualTo(ConversationContextState.empty());
    }

    @Test
    void clearingPendingClarificationProducesImmutableUpdatedState() {
        ConversationContextState state = ConversationContextState.empty()
                .withLastOrderNo("ORD-2026001")
                .withPendingClarification(PendingClarification.AWAITING_ORDER_NO);

        ConversationContextState cleared = state.withPendingClarification(null);

        assertThat(cleared.pendingClarification()).isNull();
        assertThat(cleared.lastOrderNo()).isEqualTo("ORD-2026001");
        assertThat(state.pendingClarification()).isEqualTo(PendingClarification.AWAITING_ORDER_NO);
    }
}
