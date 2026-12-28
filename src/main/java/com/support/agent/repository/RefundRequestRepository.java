package com.support.agent.repository;

import com.support.agent.model.entity.RefundRequest;
import com.support.agent.model.enums.RefundStatus;
import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RefundRequestRepository extends JpaRepository<RefundRequest, UUID> {

    Optional<RefundRequest> findByRefundNo(String refundNo);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from RefundRequest r where r.refundNo = :refundNo")
    Optional<RefundRequest> findByRefundNoForUpdate(@Param("refundNo") String refundNo);

    boolean existsByRefundNo(String refundNo);

    Optional<RefundRequest> findByApprovalId(UUID approvalId);

    Optional<RefundRequest> findFirstByOrderNoAndStatusInOrderByCreatedAtDesc(
            String orderNo, Collection<RefundStatus> statuses);

    List<RefundRequest> findByOrderNoInAndStatusIn(
            Collection<String> orderNos, Collection<RefundStatus> statuses);

    /** Sum of refund amounts for an order in a given status; used for partial refund caps. */
    @Query("select sum(r.amount) from RefundRequest r where r.orderNo = :orderNo and r.status = :status")
    BigDecimal sumAmountByOrderNoAndStatus(@Param("orderNo") String orderNo,
                                           @Param("status") RefundStatus status);
}
