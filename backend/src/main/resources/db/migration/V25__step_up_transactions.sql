-- A step-up sign-in (re-authentication that lets a signed-in holder confirm a new login email with their own provider token) is an explicit,
-- separate kind of login transaction: it records WHICH account started it and from which application session. Only a transaction carrying these
-- is ever allowed to keep a provider access token; a plain sign-in that merely returns to the same page is not a step-up.
ALTER TABLE auth_login_transaction ADD COLUMN step_up_account_id uuid REFERENCES user_identity (id);
ALTER TABLE auth_login_transaction ADD COLUMN step_up_session_id uuid;
ALTER TABLE auth_login_transaction ADD CONSTRAINT ck_login_tx_step_up CHECK ((step_up_account_id IS NULL) = (step_up_session_id IS NULL));

-- A confirmation in flight is its own state. While CONFIRMING (the holder's code is being checked at the provider) the change can be neither
-- cancelled nor expired nor confirmed a second time concurrently, and an uncertain provider outcome stays CONFIRMING for reconciliation instead of
-- being guessed. confirm_started_at is a lease: a CONFIRMING row whose lease has lapsed may be retried or reconciled.
ALTER TABLE account_email_change ADD COLUMN confirm_started_at timestamptz;
ALTER TABLE account_email_change DROP CONSTRAINT ck_email_change_state;
ALTER TABLE account_email_change ADD CONSTRAINT ck_email_change_state CHECK (state IN ('REQUESTING', 'AWAITING_CODE', 'CONFIRMING', 'COMMITTED', 'CANCELLED', 'EXPIRED', 'FAILED'));
DROP INDEX uq_email_change_open_account;
DROP INDEX uq_email_change_open_address;
CREATE UNIQUE INDEX uq_email_change_open_account ON account_email_change (user_identity_id) WHERE state IN ('REQUESTING', 'AWAITING_CODE', 'CONFIRMING');
CREATE UNIQUE INDEX uq_email_change_open_address ON account_email_change (new_email) WHERE state IN ('REQUESTING', 'AWAITING_CODE', 'CONFIRMING');
GRANT UPDATE (confirm_started_at) ON account_email_change TO hrpayroll_app;
