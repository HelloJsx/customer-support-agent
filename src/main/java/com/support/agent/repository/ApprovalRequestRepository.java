package com.support.agent.repository;

import com.support.agent.model.entity.ApprovalRequest;
import com.support.agent.model.enums.ApprovalStatus;
import java.util.List;
import java.util.Optional;
import jakarta.persistence.LockModeType;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ApprovalRequestRepository extends JpaRepository<ApprovalRequest, UUID> {

    Optional<ApprovalRequest> findByApprovalNo(String approvalNo);

    boolean existsByApprovalNo(String approvalNo);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from ApprovalRequest a where a.approvalNo = :approvalNo")
    Optional<ApprovalRequest> findByApprovalNoForUpdate(@Param("approvalNo") String approvalNo);

    @Query("select a from ApprovalRequest a where a.ticketId in "
            + "(select t.id from Ticket t where t.customerNo = :customerNo)")
    Page<ApprovalRequest> findByCustomerNo(@Param("customerNo") String customerNo, Pageable pageable);

    @Query("select a from ApprovalRequest a where a.status = :status and a.ticketId in "
            + "(select t.id from Ticket t where t.customerNo = :customerNo)")
    Page<ApprovalRequest> findByCustomerNoAndStatus(@Param("customerNo") String customerNo,
                                                    @Param("status") ApprovalStatus status,
                                                    Pageable pageable);

    Page<ApprovalRequest> findByStatus(ApprovalStatus status, Pageable pageable);

    List<ApprovalRequest> findByTicketIdOrderByCreatedAtDesc(UUID ticketId);

    long countByStatus(ApprovalStatus status);
}
