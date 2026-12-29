ALTER TABLE knowledge_documents ADD COLUMN policy_key VARCHAR(128);
ALTER TABLE knowledge_documents ADD COLUMN doc_version INTEGER NOT NULL DEFAULT 1;
ALTER TABLE knowledge_documents ADD COLUMN effective_from DATE;
ALTER TABLE knowledge_documents ADD COLUMN effective_to DATE;
ALTER TABLE knowledge_documents ADD COLUMN priority INTEGER NOT NULL DEFAULT 0;
UPDATE knowledge_documents SET policy_key = doc_key WHERE policy_key IS NULL;
ALTER TABLE knowledge_documents ALTER COLUMN policy_key SET NOT NULL;
CREATE INDEX idx_knowledge_documents_policy_key ON knowledge_documents (policy_key);
