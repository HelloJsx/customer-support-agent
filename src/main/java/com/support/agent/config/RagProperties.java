package com.support.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "app.rag")
public class RagProperties {

    /** none | pgvector */
    private String vectorStore = "none";

    private int dimension = 1536;

    private int topK = 4;

    private double minScore = 0.5;

    /** Maximum chunks retained from any single document. */
    private int maxChunksPerDocument = 2;

    /** Absolute minimum BM25 score for a keyword hit to be treated as relevant. */
    private double keywordMinScore = 1.5;

    /** Reciprocal rank fusion constant for hybrid keyword + vector retrieval. */
    private int rrfK = 60;

    private String knowledgePath = "knowledge";

    /** Index bundled knowledge documents on startup when the vector table is empty. */
    private boolean autoReindex = true;
}
