-- An account's history is read newest first, so the indexes on the two account columns also sort by time.
-- The id breaks ties between payments made in the same microsecond.
CREATE INDEX payment_from_history_idx ON payment (from_account_id, created_at DESC, id DESC);
CREATE INDEX payment_to_history_idx ON payment (to_account_id, created_at DESC, id DESC);

-- The new indexes start with the same column, so these are not needed any more.
DROP INDEX payment_from_account_idx;
DROP INDEX payment_to_account_idx;
