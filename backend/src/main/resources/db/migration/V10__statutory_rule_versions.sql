-- Payroll Step 6 (planning/PAYROLL_IMPLEMENTATION_PLAN.md): versioned statutory rule metadata (D-49, D-51).
--
-- Reference data only. A row identifies one published schedule, the wage months it governs, where it came from and the
-- SHA-256 of the classpath resource (resources/statutory) that holds its table rows. The application recomputes the
-- checksum of every resource at startup and refuses to start on any mismatch, missing resource, malformed table,
-- overlapping effective period or unknown format, so a table can never change silently under an existing identifier.
-- A later official change is a NEW row with a new identifier and period; existing rows are immutable (trigger), and the
-- runtime role has SELECT only. Nothing here calculates anything, and no payroll run, source reading or lifecycle exists.
--
-- Effective periods are whole wage months: effective_from is the first day of the first wage month and effective_to the
-- last day of the last wage month. A null effective_to means active until a later row for the same scheme supersedes it
-- (a successor is a new row; the historical row never changes). An explicit end leaves a gap with no rule version, and no
-- older version is used in its place. The PCB row carries the LHDN 2026 normal-remuneration Table 1 and its fixed
-- parameters (individual deduction, EPF qualifying limit, RM10 threshold, five-sen step) in its resource.
--
-- Research limits are preserved in review_note; none of this is a legal or payroll-compliance assurance.

CREATE TABLE statutory_rule_versions (
    rule_id                 varchar(60)  PRIMARY KEY,
    scheme                  varchar(10)  NOT NULL,
    table_format            varchar(40)  NOT NULL,
    regime                  varchar(40)  NOT NULL,
    effective_from          date         NOT NULL,
    effective_to            date,
    source_title            varchar(300) NOT NULL,
    source_url              varchar(700) NOT NULL,
    -- SHA-256 of the retained private copy of the official source document, where one is retained.
    source_document_sha256  char(64),
    resource_path           varchar(120) NOT NULL,
    resource_sha256         char(64)     NOT NULL,
    review_note             varchar(1000) NOT NULL,
    CONSTRAINT uq_statutory_rule_scheme_effective UNIQUE (scheme, effective_from),
    CONSTRAINT uq_statutory_rule_resource UNIQUE (resource_path),
    CONSTRAINT ck_statutory_rule_scheme CHECK (scheme IN ('EPF', 'SOCSO', 'EIS', 'PCB')),
    CONSTRAINT ck_statutory_rule_format CHECK (table_format IN (
        'EPF_PART_A', 'ACT4_PRE_SKBBK', 'ACT4_A1788_FIRST_PHASE', 'EIS_ACT800', 'PCB_MTD_TABLE_1')),
    CONSTRAINT ck_statutory_rule_from_first_of_month CHECK (extract(day FROM effective_from) = 1),
    CONSTRAINT ck_statutory_rule_to_end_of_month CHECK (
        effective_to IS NULL
        OR (effective_to >= effective_from
            AND effective_to = (date_trunc('month', effective_to) + interval '1 month - 1 day')::date)),
    CONSTRAINT ck_statutory_rule_resource_path CHECK (resource_path ~ '^statutory/[a-z0-9.-]+[.]csv$'),
    CONSTRAINT ck_statutory_rule_resource_sha CHECK (resource_sha256 ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_statutory_rule_source_sha CHECK (source_document_sha256 IS NULL OR source_document_sha256 ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_statutory_rule_id CHECK (rule_id ~ '^[A-Z0-9_]+$')
);

CREATE TRIGGER statutory_rule_versions_append_only
    BEFORE UPDATE OR DELETE ON statutory_rule_versions
    FOR EACH ROW EXECUTE FUNCTION append_only_guard();

INSERT INTO statutory_rule_versions (
    rule_id, scheme, table_format, regime, effective_from, effective_to,
    source_title, source_url, source_document_sha256, resource_path, resource_sha256, review_note) VALUES
('EPF_THIRD_SCHEDULE_PART_A_2025_10', 'EPF', 'EPF_PART_A', 'THIRD_SCHEDULE_2025_10', DATE '2025-10-01', NULL,
 'Employees Provident Fund Act 1991, Third Schedule, Part A, effective 1 October 2025 (October 2025 wages onward)',
 'https://www.kwsp.gov.my/documents/d/guest/third_schedule_from_-1-october-2025',
 'c4904e44f0cb15a251a59e4f34c11a1ededa0868b962b2ebd9b81270285358b1',
 'statutory/epf-part-a-2025-10.csv',
 'a990021bdf72c0691c6edf370737c67f370a548017ba99f7e8a4dfeb5607ce94',
 'All 401 Part A rows (RM0.01-RM20,000.00) parsed deterministically from the retained official PDF text layer on 2026-11-16 and validated for continuity, widths and employer+employee=total. Wages above RM20,000 are an unsupported boundary (D-52), not a rule here. Not legal or compliance assurance.'),
('ACT4_PRE_SKBBK_2024_10', 'SOCSO', 'ACT4_PRE_SKBBK', 'PRE_SKBBK', DATE '2024-10-01', DATE '2026-05-31',
 'PERKESO Employer Circular No. 3 Year 2024, Appendix 1: Third Schedule of the Employees'' Social Security Act 1969 (65 rows), effective 1 October 2024',
 'https://www.perkeso.gov.my/images/arahan/011024%20-%20EMPLOYERS%20CIRCULAR%20NO.%203%20YEAR%202024%20-%20INCREMENT%20OF%20THE%20WAGE%20CEILING%20FOR%20MONTHLY%20CONTRIBUTIONS%20FROM%20RM5K%20TO%20RM6K.pdf',
 NULL,
 'statutory/act4-pre-skbbk-2024-10.csv',
 '51f72dbcaebc9126fa3bd506fde71af7789b2550c632c737ec505f3f5217369c',
 'Rows transcribed from the circular (research record, Appendix B, read 2026-11-15; the circular PDF is not retained locally) and cross-checked row by row against Act A1788 Part I and Part IV on 2026-11-16 with no difference. Second category is employer-only in this regime. In force for wage months to May 2026.'),
('ACT4_A1788_FIRST_PHASE_2026_06', 'SOCSO', 'ACT4_A1788_FIRST_PHASE', 'SKBBK_FIRST_PHASE', DATE '2026-06-01', DATE '2028-05-31',
 'Employees'' Social Security (Amendment) Act 2026 (Act A1788), Third Schedule, First Phase: Part I (first category) and Part IV (second category); P.U.(B) 196 appoints 1 June 2026',
 'https://www.perkeso.gov.my/images/akta/ACT%204/Act_A1788_-_EMPLOYEES_SOCIAL_SECURITY_AMENDMENT_ACT_2026.pdf',
 '289195a4ea65281224bfbe3757e08b62f3095f31ecefc031418a3d0b432fe87c',
 'statutory/act4-a1788-first-phase-2026-06.csv',
 '27cec871cc5177140dd23b1d0e0fa55ecf54e44885d148dd3fff3a07e6b350a2',
 'Part I rows 1-65 and Part IV rows 1-65 parsed deterministically from the retained official PDF text layer on 2026-11-16; bounds, continuity and published totals validated. Part IV employee amounts are the published values, not assumed from Part I. Second and Third Phase tables are intentionally not seeded.'),
('EIS_ACT800_SECOND_SCHEDULE_2024_10', 'EIS', 'EIS_ACT800', 'ACT800_2024_10', DATE '2024-10-01', NULL,
 'Employment Insurance System Act 2017 (Act 800), Second Schedule as amended by Act A1725 (65 rows), effective 1 October 2024 per PERKESO Employer Circular 3/2024',
 'https://perkeso.gov.my/images/akta/ACT%20800/ACT%20A1725%20%28BI%29_EMPLOYMENT%20INSURANCE%20SYSTEM%20%28AMENDMENT%29%20ACT%202024.pdf',
 NULL,
 'statutory/eis-act800-2024-10.csv',
 '64111b145764b49b418bd348e7e1e8b1af49a0c9afdb97c446010cdbfdb95c68',
 'Rows from the research record (Appendix A, read 2026-11-15: 2022 reprint text, circular rows 1-36 and 38-65, A1725 rows 55-65); source PDFs are not retained locally. Row 37 was not visible in the circular and rests on the reprint text. Commencement notification of A1725 not located; the date rests on the circular.'),
('PCB_MTD_2026_TABLE_1', 'PCB', 'PCB_MTD_TABLE_1', 'MTD_2026_CATEGORY_1', DATE '2026-01-01', DATE '2026-12-31',
 'LHDN Specification for Monthly Tax Deduction (MTD) Calculations using Computerized Calculation for 2026 (updated 1 January 2026): normal-remuneration formula and Table 1, Category 1',
 'https://www.hasil.gov.my/wp-content/uploads/spesifikasi-kaedah-pengiraan-berkomputer-pcb-2026.pdf',
 NULL,
 'statutory/pcb-mtd-2026-table-1.csv',
 '53b8c14fee7d8d79db29a20d7df0f053bc5f13585743752a136ba0b5108c90c0',
 'Table 1 and parameters (RM9,000 individual deduction, RM4,000 EPF limit, RM10 threshold, five-sen step) from the research record PAYROLL_PCB_RESEARCH.md section 2.3 and 2.8 (specification text layer read 2026-11-15; the PDF is not retained locally). Supported profile: resident, Category 1, no claims (D-55). Valid for tax year 2026 only; later years have no version. Not legal or tax assurance.');

GRANT SELECT ON statutory_rule_versions TO hrpayroll_app;
