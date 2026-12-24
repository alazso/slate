-- Receipts of Slate 0.7.0 and earlier without a request id, or sharing one, take legacy:<operation id>. Of the
-- receipts sharing a request id, the one whose operation id is that request id keeps it.
UPDATE open_operations SET request_id = 'legacy:' || operation_id
WHERE request_id IS NULL OR request_id = '';

UPDATE open_operations SET request_id = 'legacy:' || operation_id
WHERE request_id <> operation_id
  AND request_id IN (SELECT request_id FROM open_operations GROUP BY request_id HAVING COUNT(*) > 1);

CREATE UNIQUE INDEX IF NOT EXISTS idx_open_operations_request_id ON open_operations(request_id);

ALTER TABLE open_operations ADD COLUMN player_name TEXT NULL;
ALTER TABLE open_operations ADD COLUMN content_hash TEXT NULL;
ALTER TABLE open_operations ADD COLUMN selector_version INTEGER NULL;
ALTER TABLE open_operations ADD COLUMN keys_debited INTEGER NULL;
ALTER TABLE open_operations ADD COLUMN amount_charged BIGINT NULL;
ALTER TABLE open_operations ADD COLUMN pity_before INTEGER NULL;
ALTER TABLE open_operations ADD COLUMN pity_after INTEGER NULL;
ALTER TABLE open_operations ADD COLUMN limit_reservations TEXT NULL;
ALTER TABLE open_operations ADD COLUMN roll_value TEXT NULL;
ALTER TABLE open_operations ADD COLUMN roll_seed BIGINT NULL;
ALTER TABLE open_operations ADD COLUMN effective_chance TEXT NULL;
ALTER TABLE open_operations ADD COLUMN delivery_steps TEXT NULL;
