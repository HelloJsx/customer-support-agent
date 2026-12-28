CREATE TABLE knowledge_documents (
    id UUID NOT NULL,
    doc_key VARCHAR(128) NOT NULL,
    title VARCHAR(255) NOT NULL,
    content_md TEXT NOT NULL,
    status VARCHAR(32) NOT NULL,
    version INTEGER NOT NULL DEFAULT 0,
    published_at TIMESTAMP WITH TIME ZONE,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT pk_knowledge_documents PRIMARY KEY (id),
    CONSTRAINT uk_knowledge_documents_doc_key UNIQUE (doc_key)
);

CREATE INDEX idx_knowledge_documents_status ON knowledge_documents (status);

CREATE TABLE knowledge_index_state (
    id VARCHAR(64) NOT NULL,
    active_batch VARCHAR(64) NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT pk_knowledge_index_state PRIMARY KEY (id)
);
