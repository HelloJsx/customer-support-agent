package com.support.agent.repository;

import com.support.agent.model.entity.EvaluationFeedbackCase;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface EvaluationFeedbackCaseRepository extends JpaRepository<EvaluationFeedbackCase, UUID> {

    Optional<EvaluationFeedbackCase> findByCaseId(String caseId);

    Optional<EvaluationFeedbackCase> findBySourceKey(String sourceKey);

    boolean existsByCaseId(String caseId);

    List<EvaluationFeedbackCase> findAllByOrderByCreatedAtAsc();
}
