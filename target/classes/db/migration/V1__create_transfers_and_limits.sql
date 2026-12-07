CREATE TABLE transfers (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL,
    customer_id UUID NOT NULL,
    source_account_id UUID NOT NULL,
    destination_account_id UUID NOT NULL,
    amount NUMERIC(19, 4) NOT NULL CHECK (amount > 0),
    currency CHAR(3) NOT NULL,
    status VARCHAR(16) NOT NULL CHECK (status IN ('CREATED', 'PROCESSING', 'COMPLETED', 'FAILED')),
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_transfers_distinct_accounts CHECK (source_account_id <> destination_account_id)
);

CREATE INDEX idx_transfers_customer_created
    ON transfers (customer_id, created_at DESC);

CREATE TABLE transfer_idempotency (
    user_id UUID NOT NULL,
    idempotency_key VARCHAR(255) NOT NULL,
    payload_hash CHAR(64) NOT NULL,
    transfer_id UUID NOT NULL REFERENCES transfers (id),
    source_account_id UUID NOT NULL,
    destination_account_id UUID NOT NULL,
    amount NUMERIC(19, 4) NOT NULL,
    currency CHAR(3) NOT NULL,
    response_status VARCHAR(16) NOT NULL,
    response_created_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (user_id, idempotency_key)
);

CREATE INDEX idx_transfer_idempotency_expiry
    ON transfer_idempotency (expires_at);

CREATE TABLE transfer_limit_usage (
    bucket_type VARCHAR(16) NOT NULL CHECK (bucket_type IN ('DAILY', 'NIGHT')),
    currency CHAR(3) NOT NULL,
    bucket_start TIMESTAMPTZ NOT NULL,
    used_amount NUMERIC(19, 4) NOT NULL CHECK (used_amount > 0),
    PRIMARY KEY (bucket_type, currency, bucket_start)
);
