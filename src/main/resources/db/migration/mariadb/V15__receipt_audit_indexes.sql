-- /slate audit lists receipts newest first by created_at, all of them or those of one player.
CREATE INDEX idx_open_operations_created ON open_operations(created_at);
CREATE INDEX idx_open_operations_uuid_created ON open_operations(uuid, created_at);
