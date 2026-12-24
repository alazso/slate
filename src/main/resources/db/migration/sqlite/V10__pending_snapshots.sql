-- What a pending prize gives, taken from the prize when it was won, as JSON. NULL on a row resolved against the crate
-- when it is claimed, such as one written before this migration.
ALTER TABLE pending_prizes ADD COLUMN snapshot TEXT NULL;
