package com.support.agent.common.observability;

import com.support.agent.service.ChatAdmissionService;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/**
 * Registers runtime gauges used for horizontal autoscaling. {@code chat.admission.active} tracks
 * chat requests currently being processed on this instance (synchronous and streaming pipelines
 * are held until their admission permit is released), which reflects LLM/IO-bound load better
 * than CPU utilisation.
 */
@Component
public class ChatRuntimeMetrics {

    public ChatRuntimeMetrics(ChatAdmissionService chatAdmissionService, MeterRegistry meterRegistry) {
        Gauge.builder("chat.admission.active", chatAdmissionService, ChatAdmissionService::activeRequests)
                .description("Chat requests currently being processed on this instance")
                .register(meterRegistry);
    }
}
