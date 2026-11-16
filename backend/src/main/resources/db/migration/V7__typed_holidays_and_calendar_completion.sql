-- Payroll Step 3 (planning/PAYROLL_IMPLEMENTATION_PLAN.md, revision 3, sections 3.1 and 3.2): typed holidays and the
-- D-60 calendar-completion record.
--
-- * Every existing holiday is backfilled UNCLASSIFIED. Nothing is inferred; the Admin classifies each row explicitly.
-- * No Complete calendar year is reopened or altered. A year that is already Complete keeps its status with
--   completion_rules_version NULL ("legacy-complete"): overtime history is untouched, but new overtime submission and
--   approval and payroll readiness stay blocked (by the application) until the Admin reopens it, classifies every
--   holiday and Completes it under the D-60 rules, which records version 1, the jurisdiction and the notice evidence.
-- * Two different named holidays may share one date; the same name on the same date remains unique.
-- * STATUTORY_SUBSTITUTE rows are derived by the application (D-61) and linked to the holiday they replace.
-- * Optional-event adoption itself is a later step; only its metadata shape is created here.

ALTER TABLE holiday ADD COLUMN holiday_type varchar(25) NOT NULL DEFAULT 'UNCLASSIFIED';
-- The default exists only to backfill existing rows; every later insert must state its type explicitly.
ALTER TABLE holiday ALTER COLUMN holiday_type DROP DEFAULT;
ALTER TABLE holiday ADD COLUMN mandatory_kind varchar(20);
ALTER TABLE holiday ADD COLUMN replaces_holiday_id uuid REFERENCES holiday (id);
ALTER TABLE holiday ADD COLUMN replacement_reason varchar(20);
ALTER TABLE holiday ADD COLUMN adopted_at timestamptz;
ALTER TABLE holiday ADD COLUMN adopted_by uuid;

ALTER TABLE holiday ADD CONSTRAINT ck_holiday_type CHECK (holiday_type IN (
    'UNCLASSIFIED', 'MANDATORY', 'SELECTED_SIX', 'ADDITIONAL_FEDERAL', 'OPTIONAL_COMPANY_PAID', 'STATUTORY_SUBSTITUTE'));
-- The mandatory category exists exactly for MANDATORY holidays.
ALTER TABLE holiday ADD CONSTRAINT ck_holiday_mandatory_kind CHECK (
    (holiday_type = 'MANDATORY' AND mandatory_kind IS NOT NULL AND mandatory_kind IN (
        'NATIONAL_DAY', 'AGONG_BIRTHDAY', 'RULER_OR_FT_DAY', 'WORKERS_DAY', 'MALAYSIA_DAY'))
    OR (holiday_type <> 'MANDATORY' AND mandatory_kind IS NULL));
-- The replacement origin and reason exist exactly for STATUTORY_SUBSTITUTE holidays; a holiday never replaces itself.
ALTER TABLE holiday ADD CONSTRAINT ck_holiday_replacement CHECK (
    (holiday_type = 'STATUTORY_SUBSTITUTE' AND replaces_holiday_id IS NOT NULL
        AND replacement_reason IS NOT NULL AND replacement_reason IN ('SUNDAY_REST_DAY', 'OVERLAP') AND replaces_holiday_id <> id)
    OR (holiday_type <> 'STATUTORY_SUBSTITUTE' AND replaces_holiday_id IS NULL AND replacement_reason IS NULL));
-- Adoption metadata is both present or both absent, and only an optional company-paid holiday can be adopted.
ALTER TABLE holiday ADD CONSTRAINT ck_holiday_adoption CHECK (
    (adopted_at IS NULL AND adopted_by IS NULL)
    OR (adopted_at IS NOT NULL AND adopted_by IS NOT NULL AND holiday_type = 'OPTIONAL_COMPANY_PAID'));
-- A holiday has at most one replacement per origin and reason.
CREATE UNIQUE INDEX uq_holiday_replacement ON holiday (replaces_holiday_id) WHERE replaces_holiday_id IS NOT NULL;

ALTER TABLE holiday DROP CONSTRAINT uq_holiday_date;
ALTER TABLE holiday ADD CONSTRAINT uq_holiday_date_name UNIQUE (holiday_date, name);

-- The D-60 completion record, stored with the Complete transition and cleared by Reopen.
ALTER TABLE holiday_calendar_year ADD COLUMN jurisdiction varchar(20);
ALTER TABLE holiday_calendar_year ADD COLUMN notice_declared_by uuid;
ALTER TABLE holiday_calendar_year ADD COLUMN notice_declared_at timestamptz;
ALTER TABLE holiday_calendar_year ADD COLUMN completion_rules_version smallint;

ALTER TABLE holiday_calendar_year ADD CONSTRAINT ck_calendar_year_jurisdiction CHECK (jurisdiction IS NULL OR jurisdiction IN (
    'JOHOR', 'KEDAH', 'KELANTAN', 'MELAKA', 'NEGERI_SEMBILAN', 'PAHANG', 'PERAK', 'PERLIS', 'PULAU_PINANG',
    'SELANGOR', 'TERENGGANU', 'KUALA_LUMPUR', 'PUTRAJAYA'));
ALTER TABLE holiday_calendar_year ADD CONSTRAINT ck_calendar_year_rules_version CHECK (
    completion_rules_version IS NULL OR completion_rules_version = 1);
-- Only a Complete year carries D-60 evidence; the notice actor and time are present together; a year completed under
-- the D-60 rules has the jurisdiction and the notice. A Complete year without a rules version is legacy-complete.
ALTER TABLE holiday_calendar_year ADD CONSTRAINT ck_calendar_year_d60 CHECK (
    (status = 'COMPLETE' OR (completion_rules_version IS NULL AND jurisdiction IS NULL
        AND notice_declared_by IS NULL AND notice_declared_at IS NULL))
    AND ((notice_declared_by IS NULL) = (notice_declared_at IS NULL))
    AND (completion_rules_version IS NULL OR (jurisdiction IS NOT NULL AND notice_declared_by IS NOT NULL)));
