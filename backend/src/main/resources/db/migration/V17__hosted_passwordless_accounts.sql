-- Hosted accounts hold no password: user_identity.password_hash becomes nullable (it was NOT NULL since V1).
-- Forward-only and additive: no data changes. Every existing (local) account keeps its hash, the local login treats a missing
-- hash as "cannot sign in with a password", and a database in which any row has a non-null hash is, by the hosted rules (H-8),
-- evidence of local use that hosted provisioning refuses.
ALTER TABLE user_identity ALTER COLUMN password_hash DROP NOT NULL;
