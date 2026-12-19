-- Fencing for the login-email confirmation lease. Every claim stamps the row with a fresh attempt id; every later write from that attempt (release,
-- commit, failure) and every write that depends on having READ the row (reconcile, expiry) names the exact state and attempt it saw, so a stale
-- operation can never overwrite a newer confirmation. The attempt is cleared when the claim is released.
ALTER TABLE account_email_change ADD COLUMN confirm_attempt uuid;
ALTER TABLE account_email_change ADD CONSTRAINT ck_email_change_attempt CHECK (state <> 'CONFIRMING' OR confirm_attempt IS NOT NULL);
GRANT UPDATE (confirm_attempt) ON account_email_change TO hrpayroll_app;
