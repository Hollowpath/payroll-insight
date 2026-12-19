-- Fencing for the login-email confirmation lease. Every claim stamps the row with a fresh attempt id; every later write from that attempt (release,
-- commit, failure) and every write that depends on having READ the row (reconcile, expiry) names the exact state and attempt it saw, so a stale
-- operation can never overwrite a newer confirmation. The attempt is cleared when the claim is released.
ALTER TABLE account_email_change ADD COLUMN confirm_attempt uuid;
-- A database already at V25 may hold a CONFIRMING row from before attempts existed: give it its own attempt id (it keeps its state and lease, so
-- reconcile settles it exactly as before) so the constraint below can be added without failing or losing the row.
UPDATE account_email_change SET confirm_attempt = gen_random_uuid() WHERE state = 'CONFIRMING' AND confirm_attempt IS NULL;
ALTER TABLE account_email_change ADD CONSTRAINT ck_email_change_attempt CHECK (state <> 'CONFIRMING' OR confirm_attempt IS NOT NULL);
GRANT UPDATE (confirm_attempt) ON account_email_change TO hrpayroll_app;
