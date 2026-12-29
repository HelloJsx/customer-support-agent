package com.support.agent.service;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Parses the optional YAML-like front matter block at the top of a knowledge markdown document.
 * Front matter is the single source of truth for versioning metadata; invalid front matter fails
 * fast with {@link IllegalArgumentException}.
 */
public final class KnowledgeMarkdown {

    private static final String DELIMITER = "---";
    private static final Pattern POLICY_KEY = Pattern.compile("[A-Za-z0-9._-]{1,128}");
    private static final List<String> ALLOWED_KEYS = List.of(
            "policy_key", "version", "effective_from", "effective_to", "priority");

    private KnowledgeMarkdown() {
    }

    public static Parsed parse(String docKey, String contentMd) {
        String content = contentMd == null ? "" : contentMd;
        if (content.startsWith("\uFEFF")) {
            content = content.substring(1);
        }
        String[] lines = content.split("\\R", -1);
        if (lines.length == 0 || !DELIMITER.equals(lines[0].strip())) {
            return new Parsed(defaults(docKey), contentMd == null ? "" : contentMd);
        }
        int closing = -1;
        for (int i = 1; i < lines.length; i++) {
            if (DELIMITER.equals(lines[i].strip())) {
                closing = i;
                break;
            }
        }
        if (closing < 0) {
            throw new IllegalArgumentException(docKey + ": front matter 未闭合");
        }
        Map<String, String> fields = new LinkedHashMap<>();
        for (int i = 1; i < closing; i++) {
            String line = lines[i].strip();
            if (line.isEmpty()) {
                continue;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                throw new IllegalArgumentException(docKey + ": front matter 行格式错误: " + line);
            }
            String key = line.substring(0, colon).strip();
            String value = line.substring(colon + 1).strip();
            if (!ALLOWED_KEYS.contains(key)) {
                throw new IllegalArgumentException(docKey + ": front matter 不支持字段: " + key);
            }
            if (fields.putIfAbsent(key, value) != null) {
                throw new IllegalArgumentException(docKey + ": front matter 字段重复: " + key);
            }
        }
        String policyKey = fields.getOrDefault("policy_key", docKey);
        if (!POLICY_KEY.matcher(policyKey).matches()) {
            throw new IllegalArgumentException(docKey + ": policy_key 非法: " + policyKey);
        }
        int version = parseInteger(docKey, "version", fields.get("version"), 1);
        if (version < 1) {
            throw new IllegalArgumentException(docKey + ": version 必须 >= 1");
        }
        int priority = parseInteger(docKey, "priority", fields.get("priority"), 0);
        LocalDate effectiveFrom = parseDate(docKey, "effective_from", fields.get("effective_from"));
        LocalDate effectiveTo = parseDate(docKey, "effective_to", fields.get("effective_to"));
        if (effectiveFrom != null && effectiveTo != null && !effectiveTo.isAfter(effectiveFrom)) {
            throw new IllegalArgumentException(docKey + ": effective_to 必须晚于 effective_from");
        }
        StringBuilder body = new StringBuilder();
        for (int i = closing + 1; i < lines.length; i++) {
            if (i > closing + 1) {
                body.append('\n');
            }
            body.append(lines[i]);
        }
        return new Parsed(
                new Metadata(policyKey, version, effectiveFrom, effectiveTo, priority),
                body.toString().strip());
    }

    static Metadata defaults(String docKey) {
        return new Metadata(docKey, 1, null, null, 0);
    }

    private static int parseInteger(String docKey, String key, String raw, int defaultValue) {
        if (raw == null) {
            return defaultValue;
        }
        if (raw.isBlank()) {
            throw new IllegalArgumentException(docKey + ": " + key + " 不能为空");
        }
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(docKey + ": " + key + " 不是整数: " + raw);
        }
    }

    private static LocalDate parseDate(String docKey, String key, String raw) {
        if (raw == null) {
            return null;
        }
        if (raw.isBlank()) {
            throw new IllegalArgumentException(docKey + ": " + key + " 不能为空");
        }
        try {
            return LocalDate.parse(raw);
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException(docKey + ": " + key + " 日期非法: " + raw);
        }
    }

    public record Metadata(String policyKey, int version, LocalDate effectiveFrom,
                           LocalDate effectiveTo, int priority) {
    }

    public record Parsed(Metadata metadata, String body) {
    }
}
