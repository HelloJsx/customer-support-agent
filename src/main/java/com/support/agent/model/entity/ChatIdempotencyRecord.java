package com.support.agent.model.entity;

import com.support.agent.model.enums.ChatIdempotencyStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "chat_idempotency",
        uniqueConstraints = @UniqueConstraint(columnNames = {"customer_no", "client_message_id"}))
public class ChatIdempotencyRecord extends BaseEntity {

    @Column(name = "customer_no", nullable = false, length = 64)
    private String customerNo;

    @Column(name = "client_message_id", nullable = false, length = 128)
    private String clientMessageId;

    @Column(name = "conversation_id", length = 64)
    private String conversationId;

    @Column(name = "message_hash", nullable = false, length = 64)
    private String messageHash;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private ChatIdempotencyStatus status = ChatIdempotencyStatus.PROCESSING;

    @Column(name = "response_json", columnDefinition = "TEXT")
    private String responseJson;
}
