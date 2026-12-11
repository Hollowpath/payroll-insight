-- Shared daily cap on provider ("Explain my pay") attempts. One row per UTC day; the worker reserves one unit in the SAME transaction that sets
-- payslip_explanation.attempt_marked_at, so a committed marker always has a committed reservation and a rolled-back one has neither. Both delivery
-- paths (PostgreSQL poller and SQS consumer) run the same worker code and therefore the same cap, which is configuration, not stored here.
--
-- The reservation is a single INSERT ... ON CONFLICT DO UPDATE ... WHERE attempts < cap: the row lock serializes concurrent workers, so the
-- count can never pass the cap. Nothing is ever deleted; a new UTC day simply starts a new row.

CREATE TABLE explanation_provider_budget (
    usage_day date PRIMARY KEY,
    attempts  int  NOT NULL DEFAULT 0,
    CONSTRAINT ck_explanation_provider_budget_attempts CHECK (attempts >= 0)
);

-- Runtime role: read, create the day's row, and raise only the counter. No DELETE, no TRUNCATE, no change of the day.
GRANT SELECT, INSERT ON explanation_provider_budget TO hrpayroll_app;
GRANT UPDATE (attempts) ON explanation_provider_budget TO hrpayroll_app;
