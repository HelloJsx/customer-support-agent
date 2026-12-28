package com.support.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "app.logistics")
public class LogisticsProperties {

    /** Provider implementation selector; {@code local} is the bundled deterministic adapter. */
    private String provider = "local";
}
