package com.support.agent.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * Seeds classpath markdown documents into the database when missing and loads the published
 * documents into the retrieval index on startup. Seeding tolerates concurrent instance startups
 * via the unique doc_key constraint; when this instance imported seeds it also signals other
 * instances to reload from the database.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KnowledgeDocumentBootstrap implements ApplicationRunner {

    private final KnowledgeDocumentService documentService;
    private final KnowledgeIndexSyncService knowledgeIndexSyncService;
    private final KnowledgeIndexRefreshPublisher knowledgeIndexRefreshPublisher;

    @Override
    public void run(ApplicationArguments args) {
        int imported = documentService.seedFromClasspathIfMissing();
        knowledgeIndexSyncService.refreshFromDatabase();
        if (imported > 0) {
            log.info("Imported {} classpath knowledge documents into database", imported);
            knowledgeIndexRefreshPublisher.publishRefresh();
        }
    }
}
