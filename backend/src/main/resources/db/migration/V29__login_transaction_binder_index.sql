-- Sign-out and a new sign-in start find login transactions by binder_hash (lock, cancel, and revoke their sessions). Without this index
-- each of those statements reads the whole table. Index only: no column, row, grant or trigger changes, so the V28 application runs
-- unchanged on this schema and a rollback needs no down-migration.
-- CREATE INDEX (not CONCURRENTLY) blocks writes to auth_login_transaction while it builds: stop the backend before migrating.

CREATE INDEX ix_login_tx_binder ON auth_login_transaction (binder_hash);
