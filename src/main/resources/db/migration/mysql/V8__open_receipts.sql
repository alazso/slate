-- Receipts of Slate 0.7.0 and earlier without a request id, or sharing one, take legacy:<operation id>. Of the
-- receipts sharing a request id, the one whose operation id is that request id keeps it. The derived table is
-- grouped, so it is read in full before the update changes the rows it reads.
UPDATE open_operations SET request_id = CONCAT('legacy:', operation_id)
WHERE request_id IS NULL OR request_id = '';

UPDATE open_operations SET request_id = CONCAT('legacy:', operation_id)
WHERE request_id <> operation_id
  AND request_id IN (
      SELECT shared.request_id FROM (
          SELECT request_id FROM open_operations GROUP BY request_id HAVING COUNT(*) > 1
      ) AS shared
  );

ALTER TABLE open_operations
    ADD UNIQUE INDEX idx_open_operations_request_id (request_id),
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
