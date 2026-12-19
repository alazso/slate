-- Receipts of Slate 0.7.0 and earlier without a request id, or sharing one, take legacy:<operation id>. Of the
-- receipts sharing a request id, the one whose operation id is that request id keeps it.
UPDATE open_operations SET request_id = 'legacy:' || operation_id
WHERE request_id IS NULL OR request_id = '';

UPDATE open_operations SET request_id = 'legacy:' || operation_id
WHERE request_id <> operation_id
  AND request_id IN (SELECT request_id FROM open_operations GROUP BY request_id HAVING COUNT(*) > 1);

CREATE UNIQUE INDEX IF NOT EXISTS idx_open_operations_request_id ON open_operations(request_id);

ALTER TABLE open_operations
    ADD COLUMN player_name VARCHAR(64) NULL,
    ADD COLUMN content_hash VARCHAR(64) NULL,
    ADD COLUMN selector_version INTEGER NULL,
    ADD COLUMN keys_debited INTEGER NULL,
    ADD COLUMN amount_charged BIGINT NULL,
    ADD COLUMN pity_before INTEGER NULL,
    ADD COLUMN pity_after INTEGER NULL,
    ADD COLUMN limit_reservations TEXT NULL,
    ADD COLUMN roll_value VARCHAR(32) NULL,
    ADD COLUMN roll_seed BIGINT NULL,
    ADD COLUMN effective_chance VARCHAR(32) NULL,
    ADD COLUMN delivery_steps TEXT NULL;
