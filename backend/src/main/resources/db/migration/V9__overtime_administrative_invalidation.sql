-- Payroll Step 4 (planning/PAYROLL_IMPLEMENTATION_PLAN.md, revision 3, section 3.7; D-64, D-69): administrative
-- invalidation of overtime that a newly binding holiday makes impossible. V4 is not edited: the status and
-- decision-shape checks are replaced here.
--
-- * INVALIDATED is a fourth status, distinct from REJECTED. It records who, when and why (a trimmed reason of 1..500
--   characters) and only an invalidated entry carries those three columns.
-- * An entry invalidated after approval keeps its approval history (decided_by and decided_at stay together).
-- * The submitted work date, minutes and reason remain immutable: the runtime role gets UPDATE only on the three new
--   columns in addition to the existing decision columns (V4's column-level grant).
-- * The live-entry unique index (V4) and every reservation query already count only PENDING and APPROVED, so an
--   invalidated entry releases its date and its monthly reservation without any change here.

-- V4 declared status varchar(10); INVALIDATED has 11 characters, so the column is widened (a metadata-only change).
ALTER TABLE overtime_entry ALTER COLUMN status TYPE varchar(12);

ALTER TABLE overtime_entry ADD COLUMN invalidated_by uuid;
ALTER TABLE overtime_entry ADD COLUMN invalidated_at timestamptz;
ALTER TABLE overtime_entry ADD COLUMN invalidation_reason varchar(500);

ALTER TABLE overtime_entry DROP CONSTRAINT ck_overtime_status;
ALTER TABLE overtime_entry ADD CONSTRAINT ck_overtime_status CHECK (
    status IN ('PENDING', 'APPROVED', 'REJECTED', 'INVALIDATED'));

ALTER TABLE overtime_entry DROP CONSTRAINT ck_overtime_decision_shape;
ALTER TABLE overtime_entry ADD CONSTRAINT ck_overtime_decision_shape CHECK (
    (status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL AND decision_reason IS NULL
        AND invalidated_by IS NULL AND invalidated_at IS NULL AND invalidation_reason IS NULL)
    OR (status = 'APPROVED' AND decided_by IS NOT NULL AND decided_at IS NOT NULL
        AND invalidated_by IS NULL AND invalidated_at IS NULL AND invalidation_reason IS NULL)
    -- D-47: a rejection needs a trimmed reason of 1..500 characters; an approval note stays optional.
    OR (status = 'REJECTED' AND decided_by IS NOT NULL AND decided_at IS NOT NULL
        AND decision_reason IS NOT NULL AND decision_reason = btrim(decision_reason)
        AND length(decision_reason) BETWEEN 1 AND 500
        AND invalidated_by IS NULL AND invalidated_at IS NULL AND invalidation_reason IS NULL)
    -- D-64: an administrative invalidation needs who, when and a trimmed reason; a previous approval, if any, is kept.
    OR (status = 'INVALIDATED' AND invalidated_by IS NOT NULL AND invalidated_at IS NOT NULL
        AND invalidation_reason IS NOT NULL AND invalidation_reason = btrim(invalidation_reason)
        AND length(invalidation_reason) BETWEEN 1 AND 500
        AND ((decided_by IS NULL) = (decided_at IS NULL))
        AND (decided_by IS NOT NULL OR decision_reason IS NULL))
);

GRANT UPDATE (invalidated_by, invalidated_at, invalidation_reason) ON overtime_entry TO hrpayroll_app;
