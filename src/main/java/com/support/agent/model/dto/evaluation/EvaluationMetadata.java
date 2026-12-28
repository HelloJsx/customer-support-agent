package com.support.agent.model.dto.evaluation;

public record EvaluationMetadata(
        String mode,
        String modelName,
        String promptVersion,
        String knowledgeVersion,
        String dataset,
        int datasetCount,
        boolean vectorSearchEnabled,
        String datasetVersion,
        int feedbackCaseCount) {
}
