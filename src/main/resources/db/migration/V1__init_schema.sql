-- Single baseline migration. The previous V1 never applied successfully (its seed insert referenced
-- non-existent columns, and PostgreSQL DDL is transactional), so no deployed database has it.

CREATE TABLE accounts (
    id              VARCHAR(64) PRIMARY KEY,
    owner           VARCHAR(64) NOT NULL,
    balance_cents   BIGINT NOT NULL CHECK (balance_cents >= 0),
    version         BIGINT NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- The durable idempotency record is the CLAIM (INSERT ... ON CONFLICT DO NOTHING), not a cache.
CREATE TABLE idempotency_keys (
    idempotency_key   VARCHAR(255) PRIMARY KEY,           -- "<principal>:<client key>"
    request_hash      VARCHAR(64) NOT NULL,
    status            VARCHAR(16) NOT NULL CHECK (status IN ('IN_PROGRESS', 'COMPLETED', 'FAILED')),
    response_payload  TEXT,
    locked_until      TIMESTAMPTZ NOT NULL,               -- lease: an expired IN_PROGRESS claim can be taken over
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at        TIMESTAMPTZ NOT NULL
);
CREATE INDEX idx_idempotency_expires ON idempotency_keys(expires_at);

CREATE TABLE payment_transactions (
    id                  UUID PRIMARY KEY,
    source_account_id   VARCHAR(64) NOT NULL REFERENCES accounts(id),
    target_account_id   VARCHAR(64) NOT NULL REFERENCES accounts(id),
    amount_cents        BIGINT NOT NULL CHECK (amount_cents > 0),
    status              VARCHAR(16) NOT NULL CHECK (status IN ('PENDING', 'PROCESSING', 'COMPLETED', 'FAILED')),
    -- one payment per idempotency key; set to NULL (not deleted) when the key record is purged
    idempotency_key     VARCHAR(255) UNIQUE REFERENCES idempotency_keys(idempotency_key) ON DELETE SET NULL,
    failure_reason      TEXT,
    version             BIGINT NOT NULL DEFAULT 0,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (source_account_id <> target_account_id)
);

CREATE TABLE ledger_entries (
    id              UUID PRIMARY KEY,
    transaction_id  UUID NOT NULL REFERENCES payment_transactions(id),
    account_id      VARCHAR(64) NOT NULL REFERENCES accounts(id),
    entry_type      VARCHAR(8) NOT NULL CHECK (entry_type IN ('DEBIT', 'CREDIT')),
    amount_cents    BIGINT NOT NULL CHECK (amount_cents > 0),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- hard backstop: a payment can never be posted twice, whatever the application does
    CONSTRAINT uq_ledger_tx_entry_type UNIQUE (transaction_id, entry_type)
);
CREATE INDEX idx_ledger_entries_account ON ledger_entries(account_id);

-- Transactional outbox: written in the same transaction as the ledger, relayed to Kafka afterwards.
CREATE TABLE outbox_events (
    id            BIGSERIAL PRIMARY KEY,
    aggregate_id  VARCHAR(64)  NOT NULL,
    event_type    VARCHAR(64)  NOT NULL,
    payload       TEXT         NOT NULL,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    published_at  TIMESTAMPTZ
);
CREATE INDEX idx_outbox_unpublished ON outbox_events(id) WHERE published_at IS NULL;

-- Demo accounts (owner = authenticated username).
INSERT INTO accounts (id, owner, balance_cents) VALUES
    ('ACC-123', 'alice', 100000),
    ('ACC-456', 'bob',    50000)
ON CONFLICT (id) DO NOTHING;
