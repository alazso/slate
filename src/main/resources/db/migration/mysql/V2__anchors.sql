CREATE TABLE IF NOT EXISTS crate_anchors (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    crate_id VARCHAR(128) NOT NULL,
    world_key VARCHAR(128) NOT NULL,
    x INTEGER NOT NULL,
    y INTEGER NOT NULL,
    z INTEGER NOT NULL,
    created_at BIGINT NOT NULL,
    UNIQUE INDEX uq_crate_anchors_loc (world_key, x, y, z)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;
