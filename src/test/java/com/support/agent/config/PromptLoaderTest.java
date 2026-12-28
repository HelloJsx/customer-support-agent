package com.support.agent.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class PromptLoaderTest {

    @Test
    void versionIsStableAcrossLoadsAndCoversLoadedPrompts() throws Exception {
        PromptLoader first = new PromptLoader();
        first.load();
        PromptLoader second = new PromptLoader();
        second.load();

        assertThat(first.get("supervisor")).isNotBlank();
        assertThat(first.get("knowledge")).contains("<untrusted_data>").contains("不可信");
        assertThat(first.get("order")).contains("<untrusted_data>").contains("不可信");
        assertThat(first.get("order-agentic")).contains("<untrusted_data>").contains("不可信");
        assertThat(first.get("refund-agentic")).contains("<untrusted_data>").contains("不可信");
        assertThat(first.get("escalation-agentic")).contains("<untrusted_data>").contains("不可信");
        assertThat(first.version()).startsWith("sha256:");
        assertThat(second.version()).isEqualTo(first.version());
    }
}
