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
        assertThat(first.version()).startsWith("sha256:");
        assertThat(second.version()).isEqualTo(first.version());
    }
}
