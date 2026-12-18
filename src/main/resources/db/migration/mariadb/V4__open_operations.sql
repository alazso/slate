CREATE TABLE IF NOT EXISTS open_operations (
    operation_id VARCHAR(255) NOT NULL PRIMARY KEY,
    request_id VARCHAR(255) NULL,
    uuid BINARY(16) NOT NULL,
    crate_id VARCHAR(128) NOT NULL,
    key_type VARCHAR(32) NOT NULL,
    state VARCHAR(32) NOT NULL,
    prize_id VARCHAR(128) NULL,
    error_message VARCHAR(512) NULL,
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL,
    INDEX idx_open_operations_request_uuid_crate (request_id, uuid, crate_id),
    INDEX idx_open_operations_state_updated (state, updated_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;

CREATE TABLE IF NOT EXISTS open_operation_steps (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    operation_id VARCHAR(255) NOT NULL,
    state VARCHAR(32) NOT NULL,
    message VARCHAR(512) NULL,
    created_at BIGINT NOT NULL,
    INDEX idx_open_operation_steps_operation_created (operation_id, created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;
