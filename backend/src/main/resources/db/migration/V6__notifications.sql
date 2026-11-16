-- Payroll Step 2 (planning/PAYROLL_IMPLEMENTATION_PLAN.md, revision 3, section 3.6): the generic in-app notification
-- model. Persistence and the leave/overtime producers only: no payroll, payslip or substitute-day producer exists yet.
--
-- * The recipient is a login (user_identity), because the Admin has no employee row.
-- * A notification carries only safe structured parameters (no pay amounts, sensitive or government identifiers such as
--   identity numbers, contact data or free-text reasons; a requester's display name is deliberately allowed) and an
--   allowlisted link path; recipients and links are derived by the server, never by a client.
-- * An Employee can never hold a payroll lifecycle notification (AC-NOT-3): enforced here, not only in code.
-- * Rows are never deleted and their content never edited: the runtime role may only set read_at.
-- * Nothing is back-filled for existing leave or overtime records.

CREATE TABLE notification (
    id                 uuid         PRIMARY KEY,
    recipient_user_id  uuid         NOT NULL REFERENCES user_identity (id),
    -- The recipient's role when the notification was created.
    audience_role      varchar(20)  NOT NULL,
    event_type         varchar(40)  NOT NULL,
    subject_type       varchar(40)  NOT NULL,
    subject_id         uuid         NOT NULL,
    link_path          varchar(60)  NOT NULL,
    params             jsonb        NOT NULL DEFAULT '{}'::jsonb,
    dedupe_key         varchar(120) NOT NULL,
    created_at         timestamptz  NOT NULL,
    read_at            timestamptz,
    -- Processing the same event twice for the same recipient creates one notification.
    CONSTRAINT uq_notification_dedupe UNIQUE (recipient_user_id, event_type, dedupe_key),
    CONSTRAINT ck_notification_role CHECK (audience_role IN ('ADMIN', 'PAYROLL_OFFICER', 'EMPLOYEE')),
    -- Request events exist now; the payroll, substitute and payslip names are reserved for later producers so that the
    -- Employee/payroll prohibition below is enforced by its own rule from the start.
    CONSTRAINT ck_notification_event CHECK (event_type IN (
        'LEAVE_SUBMITTED', 'LEAVE_CANCELLED', 'LEAVE_APPROVED', 'LEAVE_REJECTED',
        'OVERTIME_SUBMITTED', 'OVERTIME_APPROVED', 'OVERTIME_REJECTED',
        'SUBSTITUTE_SCHEDULED',
        'PAYROLL_SUBMITTED', 'PAYROLL_SENT_BACK', 'PAYROLL_APPROVED', 'PAYROLL_REOPENED', 'PAYROLL_PAID',
        'PAYSLIP_AVAILABLE')),
    CONSTRAINT ck_notification_link CHECK (link_path IN (
        '/approvals', '/leave', '/overtime', '/substitute-days', '/payroll', '/payslips')),
    CONSTRAINT ck_notification_params CHECK (jsonb_typeof(params) = 'object'),
    CONSTRAINT ck_notification_dedupe_key CHECK (length(dedupe_key) BETWEEN 1 AND 120),
    -- Payroll lifecycle notifications reach only the Payroll Officer or the Admin, never an Employee.
    CONSTRAINT ck_notification_employee_no_payroll CHECK (
        NOT (audience_role = 'EMPLOYEE' AND event_type LIKE 'PAYROLL\_%' ESCAPE '\'))
);
CREATE INDEX ix_notification_recipient ON notification (recipient_user_id, created_at DESC, id);

-- The recipient must be an active user whose current role equals the role snapshot being recorded, so a forged role or an
-- inactive recipient is rejected even by a direct insert. The check runs on INSERT only: audience_role stays the
-- creation-time snapshot afterwards (the runtime role cannot update it, and a later role change does not rewrite it).
CREATE FUNCTION notification_check_recipient() RETURNS trigger AS $$
DECLARE
    current_role_name varchar;
    is_active boolean;
BEGIN
    SELECT role, active INTO current_role_name, is_active FROM user_identity WHERE id = NEW.recipient_user_id;
    IF NOT FOUND OR is_active IS NOT TRUE OR current_role_name <> NEW.audience_role THEN
        RAISE EXCEPTION 'a notification recipient must be an active user whose current role equals audience_role';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER notification_recipient_check
    BEFORE INSERT ON notification
    FOR EACH ROW EXECUTE FUNCTION notification_check_recipient();

-- Least privilege: read and create, and mark read. No DELETE, and no UPDATE of any other column.
GRANT SELECT, INSERT ON notification TO hrpayroll_app;
GRANT UPDATE (read_at) ON notification TO hrpayroll_app;
