package com.support.agent.model.entity;

import com.support.agent.model.enums.RefundStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.EnumSet;
import java.util.UUID;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "refund_requests")
public class RefundRequest extends BaseEntity {

    private static final EnumSet<RefundStatus> OPEN_STATUSES = EnumSet.of(
            RefundStatus.PENDING_APPROVAL, RefundStatus.APPROVED, RefundStatus.EXECUTING);

    @Column(name = "refund_no", nullable = false, unique = true, length = 64)
    private String refundNo;

    @Column(name = "ticket_id", nullable = false)
    private UUID ticketId;

    @Column(name = "order_no", nullable = false, length = 64)
    private String orderNo;

    /** Set only for open refunds so the unique index enforces one open refund per order. */
    @Column(name = "open_order_key", length = 64)
    private String openOrderKey;

    @Column(name = "customer_no", nullable = false, length = 64)
    private String customerNo;

    @Column(name = "amount", nullable = false, precision = 12, scale = 2)
    private BigDecimal amount;

    @Column(name = "reason", columnDefinition = "TEXT")
    private String reason;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private RefundStatus status = RefundStatus.DRAFT;

    @Column(name = "approval_id")
    private UUID approvalId;

    @Column(name = "executed_at")
    private Instant executedAt;

    @Column(name = "failure_reason", columnDefinition = "TEXT")
    private String failureReason;

    @Column(name = "external_refund_no", length = 128)
    private String externalRefundNo;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    @PrePersist
    @PreUpdate
    void syncOpenOrderKey() {
        this.openOrderKey = status != null && OPEN_STATUSES.contains(status) ? orderNo : null;
    }
}
