package com.support.agent.config;

import java.time.Duration;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "app.agent")
public class AgentProperties {

    private boolean reviewerEnabled = true;

    private boolean seedDemoData = true;

    /** Enables the LangChain4j tool-calling loop for supported agents (requires app.ai.enabled). */
    private boolean toolLoopEnabled = false;

    private int maxToolRounds = 4;

    /** Maximum reviewer -> specialist revision rounds when an LLM is available. */
    private int maxReviewRounds = 1;

    /** Enables concurrent execution of read-only secondary intents (ORDER / KNOWLEDGE). */
    private boolean parallelAgentsEnabled = true;

    /** Maximum time to wait for secondary agents before returning the primary answer. */
    private Duration parallelAgentTimeout = Duration.ofSeconds(30);
}
