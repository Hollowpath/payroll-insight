-- Optional SQS delivery for "Explain my pay". PostgreSQL stays authoritative: the row is the job, its lease and its result; SQS only tells a
-- consumer which row to claim. Nothing here changes the lease, the attempt marker or the terminal states.
--
-- * next_publish_at: when the relay may next send a message for this row. NULL means "due now" (every row created before this migration, and
--   every new row). The relay reserves a row by moving it a short way forward BEFORE sending, so a crash between send and bookkeeping is
--   retried; a failed send moves it forward by a bounded backoff; a successful send moves it out by the republish interval, which is also
--   how a lost message or a dead-lettered one is recovered. Duplicate messages are harmless (the lease and the marker decide).
-- * publish_attempts: consecutive failed sends, for the backoff only.
-- * enqueued_at / sqs_message_id: the last successful send (evidence for the smoke test, never read for correctness).
-- * processed_via: which path finished the row, written in the same update as the result. POLL (PostgreSQL poller) or SQS.
--
-- Runtime role: the same narrow rule as V19. Column-level UPDATE on the new worker-owned columns only; no table-level UPDATE, no DELETE.

ALTER TABLE payslip_explanation
    ADD COLUMN next_publish_at  timestamptz,
    ADD COLUMN publish_attempts int         NOT NULL DEFAULT 0,
    ADD COLUMN enqueued_at      timestamptz,
    ADD COLUMN sqs_message_id   varchar(100),
    ADD COLUMN processed_via    varchar(8),
    ADD CONSTRAINT ck_payslip_explanation_publish_attempts CHECK (publish_attempts >= 0),
    ADD CONSTRAINT ck_payslip_explanation_processed_via CHECK (processed_via IS NULL OR processed_via IN ('POLL', 'SQS'));

-- Supports the relay's scan (QUEUED rows only, like the claim scan).
CREATE INDEX ix_payslip_explanation_publish ON payslip_explanation (next_publish_at) WHERE status = 'QUEUED';

GRANT UPDATE (next_publish_at, publish_attempts, enqueued_at, sqs_message_id, processed_via) ON payslip_explanation TO hrpayroll_app;
