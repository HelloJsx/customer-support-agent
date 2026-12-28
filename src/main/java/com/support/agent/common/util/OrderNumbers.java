package com.support.agent.common.util;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class OrderNumbers {

    private static final Pattern ORDER_NO = Pattern.compile("\\bORD-[A-Za-z0-9]{4,}\\b", Pattern.CASE_INSENSITIVE);

    private OrderNumbers() {
    }

    public static Optional<String> extract(String message) {
        List<String> matches = extractAll(message);
        return matches.isEmpty() ? Optional.empty() : Optional.of(matches.get(0));
    }

    public static List<String> extractAll(String message) {
        if (message == null) {
            return List.of();
        }
        LinkedHashSet<String> results = new LinkedHashSet<>();
        Matcher matcher = ORDER_NO.matcher(message);
        while (matcher.find()) {
            results.add(matcher.group().toUpperCase());
        }
        return List.copyOf(results);
    }
}
