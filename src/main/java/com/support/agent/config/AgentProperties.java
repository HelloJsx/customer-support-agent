package com.support.agent.config;

import java.time.Duration;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "app.agent")
public class AgentProperties {

    private boolean reviewerEnabled = true;

    private boolean seedDemoData = false;

    /** Enables the LangChain4j tool-calling loop for supported agents (requires app.ai.enabled). */
    private boolean toolLoopEnabled = false;

    private int maxToolRounds = 4;

    /** Per-tool execution timeout and overall tool-call budget per chat request. */
    private Duration toolTimeout = Duration.ofSeconds(10);

    private int maxToolCalls = 16;

    /** Maximum reviewer -> specialist revision rounds when an LLM is available. */
    private int maxReviewRounds = 1;

    /** Enables concurrent execution of read-only secondary intents (ORDER / KNOWLEDGE). */
    private boolean parallelAgentsEnabled = true;

    /** Maximum time to wait for secondary agents before returning the primary answer. */
    private Duration parallelAgentTimeout = Duration.ofSeconds(30);

    /** Overall budget for a streaming chat pipeline (LLM streaming call, review, persistence). */
    private Duration streamTimeout = Duration.ofSeconds(110);

    /** SSE emitter timeout; should be larger than streamTimeout so the inner pipeline finishes first. */
    private Duration sseTimeout = Duration.ofSeconds(120);

    /** Timeout for the long-lived conversation events SSE subscription; kept alive by heartbeats. */
    private Duration conversationEventsTimeout = Duration.ofMinutes(30);

    /** Interval between SSE heartbeat comments on conversation event streams; zero disables heartbeats. */
    private Duration conversationEventsHeartbeat = Duration.ofSeconds(15);

    /** Auto-release human takeover after this idle duration; zero or negative disables timeout. */
    private Duration takeoverTimeout = Duration.ofMinutes(30);
}
