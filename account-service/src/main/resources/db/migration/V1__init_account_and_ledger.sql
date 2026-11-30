CREATE TABLE IF NOT EXISTS users (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    full_name VARCHAR(255) NOT NULL,
    email VARCHAR(255) NOT NULL,
    phone VARCHAR(50) NOT NULL,
    password_hash VARCHAR(255) NOT NULL,
    role VARCHAR(32) NOT NULL,
    status VARCHAR(32) NOT NULL,
    created_at DATETIME(6),
    updated_at DATETIME(6),
    CONSTRAINT uk_users_email UNIQUE (email)
);

CREATE TABLE IF NOT EXISTS accounts (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    user_id VARCHAR(36) NOT NULL,
    account_number VARCHAR(32) NOT NULL,
    account_holder_name VARCHAR(255) NOT NULL,
    email VARCHAR(255) NOT NULL,
    phone VARCHAR(50) NOT NULL,
    account_type VARCHAR(32) NOT NULL,
    status VARCHAR(32) NOT NULL,
    balance DECIMAL(15, 2) NOT NULL,
    daily_transaction_limit DECIMAL(15, 2) NOT NULL,
    version BIGINT,
    created_at DATETIME(6),
    updated_at DATETIME(6),
    CONSTRAINT uk_accounts_number UNIQUE (account_number)
);

CREATE INDEX idx_accounts_user_id ON accounts (user_id);

CREATE TABLE IF NOT EXISTS ledger_entries (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    reference_id VARCHAR(64) NOT NULL,
    reference_type VARCHAR(32) NOT NULL,
    account_number VARCHAR(32) NOT NULL,
    entry_type VARCHAR(16) NOT NULL,
    amount DECIMAL(15, 2) NOT NULL,
    balance_before DECIMAL(15, 2) NOT NULL,
    balance_after DECIMAL(15, 2) NOT NULL,
    description VARCHAR(255),
    created_at DATETIME(6) NOT NULL,
    CONSTRAINT uk_ledger_ref_acc_type UNIQUE (reference_id, account_number, entry_type)
);

CREATE INDEX idx_ledger_account_created ON ledger_entries (account_number, created_at);
CREATE INDEX idx_ledger_reference ON ledger_entries (reference_id);
