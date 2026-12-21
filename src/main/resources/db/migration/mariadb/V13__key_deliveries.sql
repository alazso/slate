-- One row per store delivery of keys: the transaction id the store gave the give command, the player and the crate.
-- A give with a transaction id writes its row before it credits anything and gives nothing when the row exists, so a
-- store that runs the same command again credits once. The primary key is the only unique key of the table, since on
-- MySQL and MariaDB an insert that ignores a conflict ignores one on any unique key.
CREATE TABLE IF NOT EXISTS key_deliveries (
    transaction_id VARCHAR(128) NOT NULL,
    uuid BINARY(16) NOT NULL,
    crate_id VARCHAR(128) NOT NULL,
    amount INTEGER NOT NULL,
    key_type VARCHAR(32) NOT NULL,
    delivered_at BIGINT NOT NULL,
    PRIMARY KEY (transaction_id, uuid, crate_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;
