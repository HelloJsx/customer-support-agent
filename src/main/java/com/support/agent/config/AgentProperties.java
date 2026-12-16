package com.support.agent.config;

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
}
