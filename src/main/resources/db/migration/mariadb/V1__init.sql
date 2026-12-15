CREATE TABLE IF NOT EXISTS virtual_keys (
    uuid BINARY(16) NOT NULL,
    crate_id VARCHAR(128) NOT NULL,
    amount INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (uuid, crate_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;

CREATE TABLE IF NOT EXISTS pity (
    uuid BINARY(16) NOT NULL,
    crate_id VARCHAR(128) NOT NULL,
    count INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (uuid, crate_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;

CREATE TABLE IF NOT EXISTS cooldowns (
    uuid BINARY(16) NOT NULL,
    crate_id VARCHAR(128) NOT NULL,
    last_open_at BIGINT NOT NULL,
    PRIMARY KEY (uuid, crate_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;

CREATE TABLE IF NOT EXISTS open_log (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    uuid BINARY(16) NOT NULL,
    crate_id VARCHAR(128) NOT NULL,
    prize_id VARCHAR(128) NOT NULL,
    prize_name VARCHAR(255) NOT NULL,
    key_type VARCHAR(32) NOT NULL,
    opened_at BIGINT NOT NULL,
    INDEX idx_open_log_uuid_crate (uuid, crate_id),
    INDEX idx_open_log_crate_opened_at (crate_id, opened_at DESC),
    INDEX idx_open_log_uuid_opened_at (uuid, opened_at DESC)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;

CREATE TABLE IF NOT EXISTS pending_prizes (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    uuid BINARY(16) NOT NULL,
    crate_id VARCHAR(128) NOT NULL,
    prize_id VARCHAR(128) NOT NULL,
    created_at BIGINT NOT NULL
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;
