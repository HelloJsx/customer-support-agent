package com.support.agent.service;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolves the reference instant a knowledge query asks about. Explicit dates in the query
 * ({@code YYYY年M月D日}, {@code YYYY-MM-DD}, {@code YYYY年M月}, {@code YYYY年}) are interpreted in
 * Asia/Shanghai business time; otherwise the current instant is used.
 */
final class KnowledgeReferenceDate {

    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final Pattern CN_FULL_DATE =
            Pattern.compile("(20\\d{2})\\s*年\\s*(\\d{1,2})\\s*月\\s*(\\d{1,2})\\s*[日号]");
    private static final Pattern ISO_FULL_DATE = Pattern.compile("(20\\d{2})-(\\d{1,2})-(\\d{1,2})");
    private static final Pattern CN_YEAR_MONTH = Pattern.compile("(20\\d{2})\\s*年\\s*(\\d{1,2})\\s*月");
    private static final Pattern CN_YEAR = Pattern.compile("(20\\d{2})\\s*年");

    private KnowledgeReferenceDate() {
    }

    static Instant resolve(String query, Instant now) {
        if (query != null && !query.isBlank()) {
            Instant fullDate = firstFullDate(query);
            if (fullDate != null) {
                return fullDate;
            }
            Instant month = endOfMonth(query);
            if (month != null) {
                return month;
            }
            Instant year = endOfYear(query);
            if (year != null) {
                return year;
            }
        }
        return now;
    }

    static Instant startOfDay(LocalDate date) {
        return date.atStartOfDay(ZONE).toInstant();
    }

    private static Instant firstFullDate(String query) {
        for (Pattern pattern : new Pattern[]{CN_FULL_DATE, ISO_FULL_DATE}) {
            Matcher matcher = pattern.matcher(query);
            while (matcher.find()) {
                try {
                    LocalDate date = LocalDate.of(Integer.parseInt(matcher.group(1)),
                            Integer.parseInt(matcher.group(2)), Integer.parseInt(matcher.group(3)));
                    return startOfDay(date);
                } catch (DateTimeException ignored) {
                    // Invalid calendar date; keep looking.
                }
            }
        }
        return null;
    }

    private static Instant endOfMonth(String query) {
        Matcher matcher = CN_YEAR_MONTH.matcher(query);
        while (matcher.find()) {
            try {
                LocalDate firstOfMonth = LocalDate.of(
                        Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)), 1);
                return firstOfMonth.plusMonths(1).atStartOfDay(ZONE).toInstant().minusNanos(1);
            } catch (DateTimeException ignored) {
                // Invalid month; keep looking.
            }
        }
        return null;
    }

    private static Instant endOfYear(String query) {
        Matcher matcher = CN_YEAR.matcher(query);
        while (matcher.find()) {
            try {
                return LocalDate.of(Integer.parseInt(matcher.group(1)) + 1, 1, 1)
                        .atStartOfDay(ZONE).toInstant().minusNanos(1);
            } catch (DateTimeException ignored) {
                // Not a usable year; keep looking.
            }
        }
        return null;
    }
}
