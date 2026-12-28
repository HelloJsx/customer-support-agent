package com.support.agent.repository;

import com.support.agent.model.entity.OperationLog;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface OperationLogRepository extends JpaRepository<OperationLog, UUID> {

    Page<OperationLog> findByActionOrderByCreatedAtDesc(String action, Pageable pageable);

    Page<OperationLog> findByResourceTypeOrderByCreatedAtDesc(String resourceType, Pageable pageable);

    Page<OperationLog> findByActionAndResourceTypeOrderByCreatedAtDesc(
            String action, String resourceType, Pageable pageable);

    Page<OperationLog> findAllByOrderByCreatedAtDesc(Pageable pageable);
}
