CREATE TABLE IF NOT EXISTS transactions (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    sender_account_number VARCHAR(32) NOT NULL,
    receiver_account_number VARCHAR(32) NOT NULL,
    amount DECIMAL(15, 2) NOT NULL,
    type VARCHAR(32) NOT NULL,
    status VARCHAR(32) NOT NULL,
    description VARCHAR(255),
    failure_reason VARCHAR(512),
    reference_number VARCHAR(64),
    created_at DATETIME(6),
    completed_at DATETIME(6)
);

CREATE INDEX idx_tx_sender_created ON transactions (sender_account_number, created_at);
CREATE INDEX idx_tx_status ON transactions (status);
