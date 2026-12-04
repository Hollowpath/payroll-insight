-- TEST-ONLY, SYNTHETIC. Gives one employee a Paid January 2026 payroll run with a queued payslip job, so the REAL document worker in the
-- hosted backend container renders and issues the payslip. Run by smoke/hosted-rehearsal.mjs as the bootstrap superuser against the
-- disposable database; psql variables: run, rev, doc, emp, admin (uuids) and payload (canonical JSON). It is not a migration, is not
-- mounted into any application image, and the hosted runtime configuration has no fixture or clock override. The rows mirror what
-- payment would leave behind (run, approved revision, payment record, result row, pending document and job); all amounts are invented.
\set ON_ERROR_STOP on
BEGIN;
INSERT INTO payroll_run (id, wage_month, status, intended_payment_date, created_by, created_at, version)
VALUES (:'run', '2026-01-01', 'DRAFT', '2026-01-30', :'admin', now(), 0);
INSERT INTO payroll_revision (id, run_id, revision_no, created_by, created_at, source_fingerprint, calculation_version, canonical_schema_version,
                              canonical_payload, payload_checksum)
VALUES (:'rev', :'run', 1, :'admin', now(), repeat('f', 64), 1, 1, :'payload', encode(sha256(convert_to(:'payload', 'UTF8')), 'hex'));
UPDATE payroll_run SET status = 'PAID', current_revision_id = :'rev', approved_revision_id = :'rev', submitted_by = :'admin', submitted_at = now(),
                       approved_by = :'admin', approved_at = now(), paid_at = now() WHERE id = :'run';
INSERT INTO payment_record (id, run_id, actual_payment_date, reference, recorded_by, recorded_at)
VALUES (gen_random_uuid(), :'run', '2026-01-30', NULL, :'admin', now());
INSERT INTO payroll_employee_result (id, revision_id, employee_id, status, contractual_monthly_rate, scheduled_working_days, paid_working_days,
                                     annual_leave_days, proration_eligible_days, proration_calendar_days, basic_payable, overtime_minutes, overtime_pay,
                                     gross, total_deductions, net_pay, employer_total, pcb_k1_used)
VALUES (gen_random_uuid(), :'rev', :'emp', 'INCLUDED', 4000.00, 22, 22, 0, 31, 31, 4000.00, 0, 0.00, 4000.00, 517.65, 3482.35, 596.95, 0.00);
INSERT INTO payslip_document (id, run_id, employee_id, status, created_at) VALUES (:'doc', :'run', :'emp', 'PENDING', now());
INSERT INTO document_job (id, job_type, subject_id, status, attempts, next_attempt_at, created_at)
VALUES (gen_random_uuid(), 'PAYSLIP_RENDER', :'doc', 'PENDING', 0, now(), now());
COMMIT;
