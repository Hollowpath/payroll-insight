-- The isolated synthetic hosted rehearsal's marker (docs/hosted-demo-runbook.md, section 20). The rehearsal clock (RehearsalClock) is usable only while this
-- one row exists, names the configured run id and has not expired in REAL time. The row is written by the rehearsal launch with OWNER credentials; the
-- application's runtime role may only read it (no INSERT, UPDATE or DELETE grant), so the application can neither create nor extend a rehearsal.
-- The table is empty in every ordinary database. The lifetime is capped at 24 hours by a constraint.
CREATE TABLE rehearsal_marker (
    id         smallint     PRIMARY KEY CHECK (id = 1),
    run_id     varchar(40)  NOT NULL CHECK (run_id ~ '^[A-Za-z0-9._-]{6,40}$'),
    created_at timestamptz  NOT NULL,
    expires_at timestamptz  NOT NULL,
    CONSTRAINT ck_rehearsal_marker_lifetime CHECK (expires_at > created_at AND expires_at <= created_at + interval '24 hours')
);

GRANT SELECT ON rehearsal_marker TO hrpayroll_app;
