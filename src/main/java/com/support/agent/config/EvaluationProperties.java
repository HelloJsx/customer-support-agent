package com.support.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "app.evaluation")
public class EvaluationProperties {

    /** Spring resource path of the JSONL evaluation dataset. */
    private String dataset = "classpath:evaluation/cases.jsonl";

    /** Customer used to run evaluation conversations. */
    private String customerNo = "CUST-001";

    /** Enables optional LLM-as-judge scoring when a ChatModel is available. */
    private boolean llmJudgeEnabled = false;

    /**
     * Write-mode evaluation creates conversations, tickets, drafts and cleanup SQL against the
     * configured datasource. Disabled by default outside local/test profiles so a business or
     * production deployment cannot start a write-mode evaluation run.
     */
    private boolean writeEnabled = false;
}
