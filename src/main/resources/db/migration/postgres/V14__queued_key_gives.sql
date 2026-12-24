-- One row per give of physical keys queued for a player who was offline, whose thread took no task, or whose key's
-- item plugin was still loading its items. A delivery takes the rows of a player by setting claim_id, gives the keys,
-- then removes each row in the transaction that credits the keys that did not fit as virtual keys, so a row is given
-- once, also when several servers share the database.
-- transaction_id is the store transaction of the give, NULL for a give without one. claim_id is the delivery that
-- holds the row, as <server id>:<run id>:<uuid>, claim_server its server and claimed_at when it took the row in epoch
-- milliseconds, all NULL on a row no delivery holds. /slate audit lists a row a delivery has held for a long time.
CREATE TABLE IF NOT EXISTS queued_key_gives (
    id BIGSERIAL PRIMARY KEY,
    uuid UUID NOT NULL,
    player_name VARCHAR(64) NOT NULL,
    crate_id VARCHAR(128) NOT NULL,
    amount INTEGER NOT NULL,
    silent BOOLEAN NOT NULL,
    transaction_id VARCHAR(128) NULL,
    created_at BIGINT NOT NULL,
    claim_id VARCHAR(128) NULL,
    claim_server VARCHAR(36) NULL,
    claimed_at BIGINT NULL
);

-- A delivery reads and takes the rows of one player by uuid.
CREATE INDEX IF NOT EXISTS idx_queued_key_gives_uuid ON queued_key_gives(uuid);
