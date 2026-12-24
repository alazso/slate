-- What a pending prize still owes, as JSON. NULL on a row written before this migration, which owes the whole prize.
ALTER TABLE pending_prizes ADD COLUMN remaining TEXT NULL;
