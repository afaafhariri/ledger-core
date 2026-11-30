CREATE TABLE IF NOT EXISTS payments (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    razorpay_order_id VARCHAR(128),
    razorpay_payment_id VARCHAR(128),
    account_number VARCHAR(32) NOT NULL,
    amount DECIMAL(15, 2) NOT NULL,
    currency VARCHAR(16) NOT NULL,
    status VARCHAR(32),
    description VARCHAR(255),
    failure_reason VARCHAR(512),
    created_at DATETIME(6),
    updated_at DATETIME(6),
    CONSTRAINT uk_payments_razorpay_order UNIQUE (razorpay_order_id),
    CONSTRAINT uk_payments_razorpay_payment UNIQUE (razorpay_payment_id)
);

CREATE INDEX idx_payments_account_created ON payments (account_number, created_at);
