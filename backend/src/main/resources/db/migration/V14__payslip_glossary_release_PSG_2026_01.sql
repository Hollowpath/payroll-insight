-- Payroll glossary release 1 (planning/PAYROLL_IMPLEMENTATION_PLAN.md, sections 9, 33-37; D-80, D-82, D-83).
--
-- Releases the bilingual payslip glossary PSG-2026-01 through the existing registry created in V13. This is a forward-only,
-- append-only insert: V1-V13 are not amended, the registry's protections are unchanged (no runtime write path, no update or
-- delete, the newest release is the one in force, and a release is usable only while the classpath resource's SHA-256 equals
-- the checksum recorded here and it defines both languages for all 31 required fields).
--
-- Review record, stated plainly:
--   * Reviewer: PROJECT_OWNER_SELF_REVIEW. This is the project owner's self-review of AI-assisted draft wording that the owner
--     approved after viewing rendered sample payslips. It is NOT an independent translation, NOT legal certification and NOT an
--     assurance of statutory compliance.
--   * Review time: 2026-11-16 22:25:44 Asia/Kuala_Lumpur (+08:00), the actual time this release was prepared, fixed here.
--   * Resource: backend/src/main/resources/payslip-glossary/PSG-2026-01.json, SHA-256 below. Its 62 labels are identical to the
--     approved planning draft PSG-DRAFT-2 (checksum b71dfa87...065f); only the version field differs. Any change to the resource
--     needs a new version and a new forward-only migration, never an edit of this file or the resource.
INSERT INTO payslip_glossary_version (version_id, resource_path, resource_checksum, reviewer_identity, reviewed_at, released)
VALUES ('PSG-2026-01',
        'payslip-glossary/PSG-2026-01.json',
        'b5f6093a0877e1edc3e054b2c31787bcd6c8d6adabfe41b20d39bdc398fba441',
        'PROJECT_OWNER_SELF_REVIEW',
        TIMESTAMPTZ '2026-11-16 22:25:44+08:00',
        true);
