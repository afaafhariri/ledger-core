ALTER TABLE transactions ADD COLUMN otp_expires_at DATETIME(6);
ALTER TABLE transactions ADD COLUMN otp_attempts INT NOT NULL DEFAULT 0;
ALTER TABLE transactions ADD COLUMN version BIGINT;

CREATE INDEX idx_tx_status_otp_expires ON transactions (status, otp_expires_at);
