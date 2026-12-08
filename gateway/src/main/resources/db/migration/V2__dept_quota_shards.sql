ALTER TABLE quota_accounts
  ADD COLUMN shard_index INT NOT NULL DEFAULT 0 AFTER owner_id,
  DROP INDEX uk_owner,
  ADD UNIQUE KEY uk_owner_shard (owner_type, owner_id, shard_index),
  ADD CONSTRAINT chk_non_dept_shard_zero CHECK (owner_type = 1 OR shard_index = 0);
