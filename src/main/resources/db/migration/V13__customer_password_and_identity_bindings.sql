ALTER TABLE customers ADD COLUMN password_hash VARCHAR(255);

CREATE TABLE customer_identity_bindings (
    id UUID NOT NULL,
    provider VARCHAR(64) NOT NULL,
    subject VARCHAR(255) NOT NULL,
    customer_no VARCHAR(64) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT pk_customer_identity_bindings PRIMARY KEY (id),
    CONSTRAINT uk_customer_identity_provider_subject UNIQUE (provider, subject),
    CONSTRAINT fk_customer_identity_customer FOREIGN KEY (customer_no) REFERENCES customers (customer_no)
);

CREATE INDEX idx_customer_identity_bindings_customer_no ON customer_identity_bindings (customer_no);
