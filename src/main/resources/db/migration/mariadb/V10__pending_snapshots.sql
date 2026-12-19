-- What a pending prize gives, taken from the prize when it was won, as JSON. NULL on a row resolved against the crate
-- when it is claimed, such as one written before this migration. MEDIUMTEXT holds the encoded items of a prize
-- past the 64 KiB of TEXT.
ALTER TABLE pending_prizes ADD COLUMN snapshot MEDIUMTEXT NULL;
