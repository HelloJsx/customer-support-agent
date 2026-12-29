package com.support.agent.service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

/**
 * Reads the classpath markdown seeds under {@code knowledge/} that bootstrap the database on
 * startup and keep deterministic-mode unit tests self-contained.
 */
final class ClasspathKnowledgeDocuments {

    private ClasspathKnowledgeDocuments() {
    }

    static List<Seed> load(String knowledgePath) throws IOException {
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        Resource[] resources = resolver.getResources("classpath*:" + knowledgePath + "/*.md");
        List<Seed> seeds = new ArrayList<>();
        for (Resource resource : resources) {
            try (InputStream in = resource.getInputStream()) {
                String content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                String filename = resource.getFilename() == null ? "unknown.md" : resource.getFilename();
                KnowledgeMarkdown.Parsed parsed = KnowledgeMarkdown.parse(filename, content);
                seeds.add(new Seed(filename, extractTitle(parsed.body(), filename), content, parsed.metadata()));
            }
        }
        return seeds;
    }

    private static String extractTitle(String content, String filename) {
        for (String line : content.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("# ")) {
                return trimmed.substring(2).trim();
            }
        }
        return filename.replace(".md", "");
    }

    record Seed(String docKey, String title, String contentMd, KnowledgeMarkdown.Metadata metadata) {
    }
}
