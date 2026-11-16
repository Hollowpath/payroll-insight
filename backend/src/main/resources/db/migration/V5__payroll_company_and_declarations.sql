-- Payroll Step 1 (planning/PAYROLL_IMPLEMENTATION_PLAN.md, revision 3): company payroll settings, the one-time 2026
-- s.60D(2) forfeiture-policy declaration, and effective-dated employee declarations (work jurisdiction, tax profile,
-- Act 4 / Act 800 contribution history). Persistence only: no payroll run, calculation or lifecycle exists yet.
--
-- * Declarations are explicit. A missing row means "not declared" and is never treated as a default or a zero.
-- * History tables are append-only: the runtime role gets SELECT and INSERT only, and a trigger rejects any UPDATE or
--   DELETE by anyone (the trigger can be disabled only by an operator-run reset).
-- * Nothing is seeded and no existing employee is back-filled with an inferred declaration.
-- * The payroll year is fixed at 2026 (D-23).

CREATE FUNCTION append_only_guard() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION '% is append-only', TG_TABLE_NAME;
END;
$$ LANGUAGE plpgsql;

-- One company (D-59): a singleton row. Employer name and the one company-wide work jurisdiction.
CREATE TABLE company_payroll_settings (
    id                 smallint     PRIMARY KEY,
    employer_name      varchar(150) NOT NULL,
    work_jurisdiction  varchar(20)  NOT NULL,
    payroll_year       smallint     NOT NULL DEFAULT 2026,
    version            bigint       NOT NULL DEFAULT 0,
    created_at         timestamptz  NOT NULL,
    updated_at         timestamptz  NOT NULL,
    updated_by         uuid,
    CONSTRAINT ck_company_settings_singleton CHECK (id = 1),
    CONSTRAINT ck_company_settings_employer CHECK (employer_name = btrim(employer_name)
        AND length(employer_name) BETWEEN 1 AND 150),
    -- A Peninsular Malaysian State, Kuala Lumpur or Putrajaya. Labuan and mixed jurisdictions are unsupported (D-59).
    CONSTRAINT ck_company_settings_jurisdiction CHECK (work_jurisdiction IN (
        'JOHOR', 'KEDAH', 'KELANTAN', 'MELAKA', 'NEGERI_SEMBILAN', 'PAHANG', 'PERAK', 'PERLIS', 'PULAU_PINANG',
        'SELANGOR', 'TERENGGANU', 'KUALA_LUMPUR', 'PUTRAJAYA')),
    CONSTRAINT ck_company_settings_year CHECK (payroll_year = 2026)
);

-- One immutable declaration per payroll year (D-68). The primary key makes a second, contradictory declaration
-- impossible; applies = true makes the company unsupported (enforced by the later readiness step).
CREATE TABLE company_forfeiture_policy (
    policy_year  smallint    PRIMARY KEY,
    applies      boolean     NOT NULL,
    declared_by  uuid        NOT NULL,
    declared_at  timestamptz NOT NULL,
    CONSTRAINT ck_forfeiture_policy_year CHECK (policy_year = 2026)
);
CREATE TRIGGER company_forfeiture_policy_append_only
    BEFORE UPDATE OR DELETE ON company_forfeiture_policy
    FOR EACH ROW EXECUTE FUNCTION append_only_guard();

-- Effective-dated declared work jurisdiction per employee (D-67). It is compared with the company jurisdiction by the
-- later readiness step; a mismatch there blocks readiness and never activates another calendar.
CREATE TABLE employee_work_jurisdiction (
    id              uuid         PRIMARY KEY,
    employee_id     uuid         NOT NULL REFERENCES employee (id),
    effective_from  date         NOT NULL,
    jurisdiction    varchar(20)  NOT NULL,
    reason          varchar(200) NOT NULL,
    created_at      timestamptz  NOT NULL,
    created_by      uuid,
    CONSTRAINT uq_work_jurisdiction_employee_effective UNIQUE (employee_id, effective_from),
    CONSTRAINT ck_work_jurisdiction_value CHECK (jurisdiction IN (
        'JOHOR', 'KEDAH', 'KELANTAN', 'MELAKA', 'NEGERI_SEMBILAN', 'PAHANG', 'PERAK', 'PERLIS', 'PULAU_PINANG',
        'SELANGOR', 'TERENGGANU', 'KUALA_LUMPUR', 'PUTRAJAYA')),
    CONSTRAINT ck_work_jurisdiction_reason CHECK (reason = btrim(reason) AND length(reason) BETWEEN 1 AND 200),
    CONSTRAINT ck_work_jurisdiction_year CHECK (extract(year FROM effective_from) BETWEEN 2000 AND 2100)
);
CREATE TRIGGER employee_work_jurisdiction_append_only
    BEFORE UPDATE OR DELETE ON employee_work_jurisdiction
    FOR EACH ROW EXECUTE FUNCTION append_only_guard();

-- Effective-dated tax-profile declaration (D-24, D-55). Every item is explicit: YES, NO or NOT_DECLARED. The
-- existing three declaration columns on employee are unchanged and are not reconciled here.
CREATE TABLE employee_tax_declaration (
    id                        uuid         PRIMARY KEY,
    employee_id               uuid         NOT NULL REFERENCES employee (id),
    effective_from            date         NOT NULL,
    tax_residency             varchar(20)  NOT NULL,
    category_1                varchar(12)  NOT NULL,
    prior_employer_income     varchar(12)  NOT NULL,
    tp1_optional_claims       varchar(12)  NOT NULL,
    zakat                     varchar(12)  NOT NULL,
    disability                varchar(12)  NOT NULL,
    dependants                varchar(12)  NOT NULL,
    benefits_in_kind          varchar(12)  NOT NULL,
    living_accommodation      varchar(12)  NOT NULL,
    additional_remuneration   varchar(12)  NOT NULL,
    special_tax_regime        varchar(12)  NOT NULL,
    reason                    varchar(200) NOT NULL,
    created_at                timestamptz  NOT NULL,
    created_by                uuid,
    CONSTRAINT uq_tax_declaration_employee_effective UNIQUE (employee_id, effective_from),
    CONSTRAINT ck_tax_declaration_residency CHECK (tax_residency IN ('RESIDENT', 'NOT_RESIDENT', 'NOT_DECLARED')),
    CONSTRAINT ck_tax_declaration_flags CHECK (
        category_1 IN ('YES', 'NO', 'NOT_DECLARED')
        AND prior_employer_income IN ('YES', 'NO', 'NOT_DECLARED')
        AND tp1_optional_claims IN ('YES', 'NO', 'NOT_DECLARED')
        AND zakat IN ('YES', 'NO', 'NOT_DECLARED')
        AND disability IN ('YES', 'NO', 'NOT_DECLARED')
        AND dependants IN ('YES', 'NO', 'NOT_DECLARED')
        AND benefits_in_kind IN ('YES', 'NO', 'NOT_DECLARED')
        AND living_accommodation IN ('YES', 'NO', 'NOT_DECLARED')
        AND additional_remuneration IN ('YES', 'NO', 'NOT_DECLARED')
        AND special_tax_regime IN ('YES', 'NO', 'NOT_DECLARED')),
    -- Category 1 (single, individual deduction only) contradicts declared dependants and a non-resident status.
    CONSTRAINT ck_tax_declaration_category_dependants CHECK (NOT (category_1 = 'YES' AND dependants = 'YES')),
    CONSTRAINT ck_tax_declaration_category_residency CHECK (NOT (category_1 = 'YES' AND tax_residency = 'NOT_RESIDENT')),
    CONSTRAINT ck_tax_declaration_reason CHECK (reason = btrim(reason) AND length(reason) BETWEEN 1 AND 200),
    CONSTRAINT ck_tax_declaration_year CHECK (extract(year FROM effective_from) BETWEEN 2000 AND 2100)
);
CREATE TRIGGER employee_tax_declaration_append_only
    BEFORE UPDATE OR DELETE ON employee_tax_declaration
    FOR EACH ROW EXECUTE FUNCTION append_only_guard();

-- Effective-dated Act 4 (SOCSO) and Act 800 (EIS) contribution history (D-53): either a first-contribution date or an
-- explicit no-prior-contribution state, never both and never neither.
CREATE TABLE employee_contribution_history (
    id                       uuid         PRIMARY KEY,
    employee_id              uuid         NOT NULL REFERENCES employee (id),
    act                      varchar(10)  NOT NULL,
    effective_from           date         NOT NULL,
    first_contribution_date  date,
    no_prior_contribution    boolean      NOT NULL,
    reason                   varchar(200) NOT NULL,
    created_at               timestamptz  NOT NULL,
    created_by               uuid,
    CONSTRAINT uq_contribution_history_employee_act_effective UNIQUE (employee_id, act, effective_from),
    CONSTRAINT ck_contribution_history_act CHECK (act IN ('ACT_4', 'ACT_800')),
    CONSTRAINT ck_contribution_history_exclusive CHECK (
        (no_prior_contribution AND first_contribution_date IS NULL)
        OR (NOT no_prior_contribution AND first_contribution_date IS NOT NULL)),
    -- A declared first contribution cannot be later than the date the declaration takes effect.
    CONSTRAINT ck_contribution_history_first_not_after_effective CHECK (
        no_prior_contribution OR first_contribution_date <= effective_from),
    CONSTRAINT ck_contribution_history_reason CHECK (reason = btrim(reason) AND length(reason) BETWEEN 1 AND 200),
    CONSTRAINT ck_contribution_history_year CHECK (extract(year FROM effective_from) BETWEEN 2000 AND 2100)
);
CREATE TRIGGER employee_contribution_history_append_only
    BEFORE UPDATE OR DELETE ON employee_contribution_history
    FOR EACH ROW EXECUTE FUNCTION append_only_guard();

-- Least privilege, explicit grants only (no default privileges, no DELETE).
GRANT SELECT, INSERT ON company_payroll_settings TO hrpayroll_app;
GRANT UPDATE (employer_name, work_jurisdiction, version, updated_at, updated_by) ON company_payroll_settings
    TO hrpayroll_app;
GRANT SELECT, INSERT ON company_forfeiture_policy, employee_work_jurisdiction, employee_tax_declaration,
    employee_contribution_history TO hrpayroll_app;
