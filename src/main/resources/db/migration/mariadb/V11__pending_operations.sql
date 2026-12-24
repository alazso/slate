-- The receipt in open_operations of the opening that won a pending prize. NULL on a row written before this
-- migration, which no receipt names.
ALTER TABLE pending_prizes ADD COLUMN operation_id VARCHAR(255) NULL;

-- Whether a claim gave part of a pending prize with an unknown outcome, such as a command that threw, and kept the
-- rest pending. NULL on a row written before this migration.
ALTER TABLE pending_prizes ADD COLUMN outcome_unknown BOOLEAN NULL;
