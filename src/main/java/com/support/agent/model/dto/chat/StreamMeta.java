package com.support.agent.model.dto.chat;

import com.support.agent.model.enums.Intent;

public record StreamMeta(
        String conversationId,
        String ticketNo,
        Intent intent,
        double confidence,
        String routingReason) {
}
