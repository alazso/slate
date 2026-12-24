-- One row per key give: what ran it (give_source: command, store, give-all, offline-delivery or editor), the store
-- transaction id or NULL, the player, the crate, the key type and amount asked for, and where the keys went: placed in
-- the inventory, dropped at drop_world drop_x drop_y drop_z, credited as virtual keys, or queued until the player is
-- online. A give that queues its keys writes one row with queued set, and the delivery of the queued give writes
-- another with the give_source offline-delivery. server_id is the server that ran the give and created_at when, in
-- epoch milliseconds. /slate audit lists the rows of a player beside the receipts of the player's openings.
CREATE TABLE IF NOT EXISTS key_gives (
    id BIGSERIAL PRIMARY KEY,
    uuid UUID NOT NULL,
    player_name VARCHAR(64) NULL,
    crate_id VARCHAR(128) NOT NULL,
    key_type VARCHAR(32) NOT NULL,
    amount INTEGER NOT NULL,
    give_source VARCHAR(32) NOT NULL,
    transaction_id VARCHAR(128) NULL,
    placed INTEGER NOT NULL,
    dropped INTEGER NOT NULL,
    drop_world VARCHAR(128) NULL,
    drop_x INTEGER NULL,
    drop_y INTEGER NULL,
    drop_z INTEGER NULL,
    credited INTEGER NOT NULL,
    queued INTEGER NOT NULL,
    server_id VARCHAR(36) NULL,
    created_at BIGINT NOT NULL
);

-- /slate audit lists the rows of one player newest first.
CREATE INDEX IF NOT EXISTS idx_key_gives_uuid_created ON key_gives(uuid, created_at);
