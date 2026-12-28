package com.support.agent.service;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Splits markdown knowledge documents into heading-aware chunks. Each chunk carries the full
 * heading path (e.g. {@code 退款与退货政策 > 退款到账时间}) and a document-local sequential index.
 */
final class KnowledgeChunker {

    private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+(.+?)\\s*#*\\s*$");
    private static final Pattern PARAGRAPH = Pattern.compile("\\n\\s*\\n");
    private static final int MIN_CHUNK_LENGTH = 12;
    private static final int MAX_CHUNK_LENGTH = 800;

    private KnowledgeChunker() {
    }

    static List<Chunk> chunk(String source, String title, String content) {
        List<Chunk> chunks = new ArrayList<>();
        if (content == null) {
            return chunks;
        }
        String[] headings = new String[7];
        StringBuilder body = new StringBuilder();
        int[] chunkIndex = {0};
        for (String line : content.split("\\R")) {
            Matcher matcher = HEADING.matcher(line.trim());
            if (matcher.matches()) {
                flush(chunks, source, title, headingPath(headings, title), body, chunkIndex);
                int level = matcher.group(1).length();
                headings[level] = matcher.group(2).trim();
                for (int lower = level + 1; lower < headings.length; lower++) {
                    headings[lower] = null;
                }
            } else {
                body.append(line).append('\n');
            }
        }
        flush(chunks, source, title, headingPath(headings, title), body, chunkIndex);
        return chunks;
    }

    private static void flush(List<Chunk> chunks, String source, String title, String headingPath,
                              StringBuilder body, int[] chunkIndex) {
        String raw = body.toString().trim();
        body.setLength(0);
        if (raw.isEmpty()) {
            return;
        }
        List<String> paragraphs = new ArrayList<>();
        for (String paragraph : PARAGRAPH.split(raw)) {
            String cleaned = clean(paragraph);
            if (!cleaned.isEmpty()) {
                paragraphs.add(cleaned);
            }
        }
        StringBuilder current = new StringBuilder();
        for (String paragraph : paragraphs) {
            if (paragraph.length() > MAX_CHUNK_LENGTH) {
                emit(chunks, source, title, headingPath, current.toString(), chunkIndex);
                current.setLength(0);
                for (int start = 0; start < paragraph.length(); start += MAX_CHUNK_LENGTH) {
                    emit(chunks, source, title, headingPath,
                            paragraph.substring(start, Math.min(paragraph.length(), start + MAX_CHUNK_LENGTH)),
                            chunkIndex);
                }
                continue;
            }
            if (current.length() > 0 && current.length() + 1 + paragraph.length() > MAX_CHUNK_LENGTH) {
                emit(chunks, source, title, headingPath, current.toString(), chunkIndex);
                current.setLength(0);
            }
            if (current.length() > 0) {
                current.append(' ');
            }
            current.append(paragraph);
        }
        emit(chunks, source, title, headingPath, current.toString(), chunkIndex);
    }

    private static void emit(List<Chunk> chunks, String source, String title, String headingPath,
                             String text, int[] chunkIndex) {
        String cleaned = text.trim();
        if (cleaned.length() < MIN_CHUNK_LENGTH) {
            return;
        }
        chunks.add(new Chunk(source, title, headingPath, chunkIndex[0]++, cleaned));
    }

    private static String headingPath(String[] headings, String title) {
        List<String> parts = new ArrayList<>();
        for (int level = 1; level < headings.length; level++) {
            if (headings[level] != null && !headings[level].isBlank()) {
                parts.add(headings[level]);
            }
        }
        return parts.isEmpty() ? title : String.join(" > ", parts);
    }

    private static String clean(String text) {
        return text.replaceAll("(?m)^[-*]\\s+", "")
                .replaceAll("\\s+", " ")
                .trim();
    }

    record Chunk(String source, String title, String headingPath, int chunkIndex, String text) {
    }
}
