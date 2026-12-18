CREATE TABLE IF NOT EXISTS slate_currencies (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    name VARCHAR(128) NOT NULL,
    symbol VARCHAR(32) NULL,
    decimals INTEGER NOT NULL DEFAULT 0,
    default_balance VARCHAR(255) NOT NULL DEFAULT '0',
    min_balance VARCHAR(255) NOT NULL DEFAULT '0',
    max_balance VARCHAR(255) NULL,
    transferable BOOLEAN NOT NULL DEFAULT FALSE,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;

CREATE TABLE IF NOT EXISTS slate_currency_balances (
    account_type VARCHAR(32) NOT NULL,
    account_id VARCHAR(128) NOT NULL,
    currency_id VARCHAR(64) NOT NULL,
    balance VARCHAR(255) NOT NULL,
    updated_at BIGINT NOT NULL,
    PRIMARY KEY (account_type, account_id, currency_id),
    INDEX idx_currency_balances_currency (currency_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;

CREATE TABLE IF NOT EXISTS slate_currency_transactions (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    operation_id VARCHAR(255) NULL,
    transaction_key VARCHAR(255) NULL,
    account_type VARCHAR(32) NOT NULL,
    account_id VARCHAR(128) NOT NULL,
    provider_id VARCHAR(64) NOT NULL,
    currency_id VARCHAR(64) NOT NULL,
    type VARCHAR(64) NOT NULL,
    amount VARCHAR(255) NOT NULL,
    before_balance VARCHAR(255) NULL,
    after_balance VARCHAR(255) NULL,
    status VARCHAR(64) NOT NULL,
    reason VARCHAR(255) NOT NULL,
    metadata_json TEXT NULL,
    created_at BIGINT NOT NULL,
    INDEX idx_currency_tx_account (account_type, account_id, created_at DESC),
    INDEX idx_currency_tx_operation (operation_id),
    INDEX idx_currency_tx_provider_currency (provider_id, currency_id, created_at DESC),
    UNIQUE INDEX idx_currency_tx_unique_op_key (operation_id, transaction_key)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;
