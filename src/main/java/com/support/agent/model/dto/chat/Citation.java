package com.support.agent.model.dto.chat;

/**
 * A citation returned by the knowledge agent, pointing at the source document chunk.
 */
public record Citation(String source, String title, String snippet, double score,
                       String headingPath, int chunkIndex) {

    public Citation(String source, String title, String snippet, double score) {
        this(source, title, snippet, score, null, 0);
    }

    public Citation withScore(double newScore) {
        return new Citation(source, title, snippet, newScore, headingPath, chunkIndex);
    }
}
