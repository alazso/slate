-- What the prize an opening selected gives, as JSON in the format of pending_prizes.snapshot: each item as its
-- definition from the crate file, the reward commands and the rendered messages. Startup recovery queues the parts
-- whose delivery never started from it. NULL on a receipt written before this migration and on an empty roll.
ALTER TABLE open_operations ADD COLUMN prize_snapshot TEXT NULL;

-- The claim that took a pending prize, as <server id>:<run id>:<claim uuid>, so no other claim gives it. NULL on a
-- pending prize no claim holds, and 'unknown' on the part of one whose claim started giving that part and stopped
-- before it recorded the outcome.
ALTER TABLE pending_prizes ADD COLUMN claim_id VARCHAR(128) NULL;

-- The part of the pending prize the claim of claim_id started giving last: ITEMS, MESSAGES or COMMAND, the first
-- reward command still owed. remaining and snapshot then hold what the row owed when that part started. NULL on a
-- pending prize no claim started.
ALTER TABLE pending_prizes ADD COLUMN claim_part VARCHAR(16) NULL;

-- The id of the server that wrote the receipt, from the file server-id.txt of its plugin data folder. Startup recovery
-- ends only the receipts of its own server. NULL on a receipt written before this migration, which startup recovery
-- never ends.
ALTER TABLE open_operations ADD COLUMN server_id VARCHAR(36) NULL;

-- The id of the server whose claim holds the pending prize, as open_operations.server_id. Startup recovery ends only
-- the claims of its own server.
ALTER TABLE pending_prizes ADD COLUMN claim_server VARCHAR(36) NULL;

-- When the claim of claim_id took the pending prize, in epoch milliseconds. NULL on a pending prize no claim holds.
-- /slate audit lists a pending prize a claim has held for a long time, such as the claim of a server id no longer in use.
ALTER TABLE pending_prizes ADD COLUMN claimed_at BIGINT NULL;

-- Startup recovery reads and locks the pending prizes of the claims of its own server by claim_server.
CREATE INDEX IF NOT EXISTS idx_pending_prizes_claim_server ON pending_prizes(claim_server);

-- The receipt in open_operations of the opening that wrote the row. NULL on a row written before this migration.
ALTER TABLE open_log ADD COLUMN operation_id VARCHAR(255) NULL;
