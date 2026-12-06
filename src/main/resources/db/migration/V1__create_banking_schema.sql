CREATE TABLE customer (
    customer_id VARCHAR(64) PRIMARY KEY,
    full_name VARCHAR(200) NOT NULL,
    email VARCHAR(320) UNIQUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE account (
    account_id VARCHAR(64) PRIMARY KEY,
    customer_id VARCHAR(64) NOT NULL REFERENCES customer(customer_id),
    balance NUMERIC(19, 2) NOT NULL DEFAULT 0 CHECK (balance >= 0),
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE'
        CHECK (status IN ('ACTIVE', 'INACTIVE', 'CLOSED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_account_customer_id ON account(customer_id);

CREATE TABLE bank_transaction (
    transaction_id VARCHAR(100) PRIMARY KEY,
    type VARCHAR(16) NOT NULL CHECK (type IN ('DEPOSIT', 'WITHDRAWAL', 'TRANSFER')),
    amount NUMERIC(19, 2),
    -- Preserve submitted identifiers so rejected attempts for unknown accounts remain auditable.
    source_account_id VARCHAR(64),
    destination_account_id VARCHAR(64),
    status VARCHAR(16) NOT NULL
        CHECK (status IN ('PROCESSING', 'SUCCESS', 'FAILED', 'REJECTED')),
    error_reason VARCHAR(500),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    completed_at TIMESTAMPTZ
);

CREATE INDEX idx_transaction_source_created
    ON bank_transaction(source_account_id, created_at DESC);
CREATE INDEX idx_transaction_destination_created
    ON bank_transaction(destination_account_id, created_at DESC);
CREATE INDEX idx_transaction_status_created
    ON bank_transaction(status, created_at DESC);

CREATE TABLE transaction_audit (
    audit_id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transaction_id VARCHAR(100) NOT NULL REFERENCES bank_transaction(transaction_id),
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    thread_name VARCHAR(120) NOT NULL,
    operation VARCHAR(16) NOT NULL,
    result VARCHAR(16) NOT NULL,
    duration_ms BIGINT NOT NULL CHECK (duration_ms >= 0),
    error_category VARCHAR(64),
    reason VARCHAR(500)
);

CREATE INDEX idx_transaction_audit_transaction
    ON transaction_audit(transaction_id, occurred_at);

CREATE TABLE failed_transaction (
    transaction_id VARCHAR(100) PRIMARY KEY REFERENCES bank_transaction(transaction_id),
    error_category VARCHAR(64) NOT NULL,
    reason VARCHAR(500) NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
