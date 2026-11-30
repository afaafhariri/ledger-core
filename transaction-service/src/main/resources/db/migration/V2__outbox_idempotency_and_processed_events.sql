CREATE TABLE IF NOT EXISTS outbox_events (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    aggregate_type VARCHAR(64) NOT NULL,
    aggregate_id VARCHAR(64) NOT NULL,
    topic VARCHAR(128) NOT NULL,
    event_key VARCHAR(128) NOT NULL,
    payload TEXT NOT NULL,
    status VARCHAR(32) NOT NULL,
    retry_count INT NOT NULL DEFAULT 0,
    last_error VARCHAR(512),
    created_at DATETIME(6) NOT NULL,
    published_at DATETIME(6)
);

CREATE INDEX idx_tx_outbox_status_created ON outbox_events (status, created_at);

CREATE TABLE IF NOT EXISTS idempotency_records (
    idempotency_key VARCHAR(128) NOT NULL PRIMARY KEY,
    user_id VARCHAR(64) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    response_body TEXT NOT NULL,
    http_status INT NOT NULL,
    created_at DATETIME(6) NOT NULL
);

CREATE TABLE IF NOT EXISTS processed_events (
    event_id VARCHAR(128) NOT NULL PRIMARY KEY,
    topic VARCHAR(128) NOT NULL,
    processed_at DATETIME(6) NOT NULL
);
