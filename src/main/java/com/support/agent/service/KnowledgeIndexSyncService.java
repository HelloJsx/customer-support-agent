package com.support.agent.service;

import com.support.agent.model.entity.KnowledgeIndexState;
import com.support.agent.model.enums.KnowledgeDocumentStatus;
import com.support.agent.repository.KnowledgeDocumentRepository;
import com.support.agent.repository.KnowledgeIndexStateRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Keeps the instance-local knowledge snapshot (BM25 index + active vector batch) in sync with the
 * database. The database is the source of truth; a cheap fingerprint of published document
 * versions plus the active vector batch lets instances skip redundant rebuilds and recover from
 * missed pub/sub signals (restart, Redis reconnect, transaction rollback race).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeIndexSyncService {

    private final PublishedKnowledgeSourceLoader sourceLoader;
    private final KnowledgeDocumentRepository documentRepository;
    private final KnowledgeIndexStateRepository indexStateRepository;
    private final KnowledgeService knowledgeService;

    private volatile String appliedFingerprint;

    /**
     * Rebuilds the local snapshot unconditionally from the database and records the applied
     * fingerprint. Uses a fresh transaction so it is safe to call from a transaction
     * {@code afterCommit} callback.
     */
    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public void refreshFromDatabase() {
        String fingerprint = currentFingerprint();
        knowledgeService.refreshDocuments(sourceLoader.loadPublished());
        knowledgeService.reloadActiveBatch();
        appliedFingerprint = fingerprint;
        log.info("Knowledge index refreshed from database (fingerprint={})", fingerprint);
    }

    /**
     * Reloads the local snapshot only when published documents or the active vector batch differ
     * from what this instance last applied. Returns {@code true} when a reload happened.
     */
    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public boolean refreshIfChanged() {
        String fingerprint = currentFingerprint();
        String previous = appliedFingerprint;
        if (fingerprint.equals(previous)) {
            return false;
        }
        knowledgeService.refreshDocuments(sourceLoader.loadPublished());
        knowledgeService.reloadActiveBatch();
        appliedFingerprint = fingerprint;
        log.info("Knowledge index changed ({} -> {}); refreshed snapshot from database", previous, fingerprint);
        return true;
    }

    String currentFingerprint() {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            List<Object[]> rows = documentRepository.findFingerprintRows(KnowledgeDocumentStatus.PUBLISHED);
            for (Object[] row : rows) {
                digest.update(String.valueOf(row[0]).getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                digest.update(String.valueOf(row[1]).getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            digest.update(activeBatch().getBytes(StandardCharsets.UTF_8));
            return "sha256:" + HexFormat.of().formatHex(digest.digest()).substring(0, 16);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private String activeBatch() {
        try {
            return Optional.ofNullable(indexStateRepository.findById(KnowledgeService.ACTIVE_INDEX_STATE_ID))
                    .flatMap(optional -> optional)
                    .map(KnowledgeIndexState::getActiveBatch)
                    .orElse("");
        } catch (Exception ex) {
            log.debug("Failed to read active knowledge vector batch for fingerprint: {}", ex.getMessage());
            return "";
        }
    }
}
