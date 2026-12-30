package com.support.agent.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * Seeds classpath markdown documents into the database when missing and loads the published
 * documents into the retrieval index on startup.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KnowledgeDocumentBootstrap implements ApplicationRunner {

    private final KnowledgeDocumentService documentService;
    private final KnowledgeIndexSyncService knowledgeIndexSyncService;

    @Override
    public void run(ApplicationArguments args) {
        int imported = documentService.seedFromClasspathIfMissing();
        knowledgeIndexSyncService.refreshFromDatabase();
        if (imported > 0) {
            log.info("Imported {} classpath knowledge documents into database", imported);
        }
    }
}
