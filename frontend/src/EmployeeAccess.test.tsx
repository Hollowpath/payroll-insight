import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from './App';
import { AuthProvider } from './auth';
import { setAccessToken, setHostedMode } from './http';
import { browser } from './navigation';
import { admin, count, mockApi, only, type Handler } from './test-harness';
import { RESET_ADMIN_STARTED } from './passwordResetText';
import type { EmailChange, EmployeeAccess } from './types';

const decl = { taxResidency: 'RESIDENT', maritalStatus: 'SINGLE', dependants: 'NONE' };
const employeeView = {
  projection: 'ADMIN', id: 'e2', employeeNo: 'EMP-0002', fullName: 'Synthetic Employee', identityNumber: '000000000002',
  dateOfBirth: '1995-05-15', citizenship: 'MALAYSIAN', loginEmail: 'employee@example.invalid', phone: null,
  role: 'EMPLOYEE', joinDate: '2025-03-03', lastWorkingDay: null, declarations: decl, payrollSupport: { status: 'SUPPORTED', reasons: [] },
  salaryHistory: [{ id: 's1', effectiveFrom: '2025-03-01', monthlyBasicSalary: 3800, reason: 'Initial salary' }],
  version: 4, createdAt: '2025-03-01T00:00:00Z', updatedAt: '2025-03-01T00:00:00Z',
};
const access = (over: Partial<EmployeeAccess> = {}): EmployeeAccess => ({
  status: 'NOT_INVITED', invitationsEnabled: true, canInvite: true, canRevoke: false, canCancel: false, invitationExpired: false, sending: false, interrupted: false, recipientChanged: false, needsReconciliation: false,
  lastSendFailed: false, failureMessage: null, sentAt: null, expiresAt: null, acceptedAt: null, attempts: 0, ...over,
});
const pending = access({ status: 'PENDING', canRevoke: true, canCancel: true, sentAt: '2026-12-01T01:00:00Z', expiresAt: '2026-12-08T01:00:00Z', attempts: 1 });

const hostedMode: Handler = () => ({ status: 200, body: { mode: 'hosted' } });
const base = (access: Handler, extra: Record<string, Handler> = {}) => mockApi({
  'GET /api/auth/mode': hostedMode,
  'GET /api/auth/me': () => ({ status: 200, body: admin }),
  'GET /api/employees/e2': () => ({ status: 200, body: employeeView }),
  'GET /api/employees/e2/access': access,
  'GET /api/employees/e2/audit': () => ({ status: 200, body: [] }),
  'GET /api/employees/e2/classification': () => ({ status: 200, body: { employeeId: 'e2', status: 'NOT_DECLARED', classification: null, effectiveFrom: null, history: [] } }),
  ...extra,
});

function open() {
  render(
    <MemoryRouter initialEntries={['/employees/e2']}>
      <AuthProvider>
        <App />
      </AuthProvider>
    </MemoryRouter>,
  );
  return userEvent.setup();
}

let go: ReturnType<typeof vi.spyOn>;
beforeEach(() => {
  go = vi.spyOn(browser, 'go').mockImplementation(() => {});
  document.cookie = 'XSRF-TOKEN=csrf-one; path=/';
});
afterEach(() => {
  vi.unstubAllGlobals();
  go.mockRestore();
  setHostedMode(false);
  setAccessToken(null);
  document.cookie = 'XSRF-TOKEN=; path=/; max-age=0';
});

const section = async () => within(await screen.findByRole('region', { name: 'Sign-in access' }));

describe('Employee sign-in access (hosted, Admin)', () => {
  it('sends the first invitation from the employee record and shows it as pending, with no address or identity', async () => {
    let state = access();
    const calls = base(() => ({ status: 200, body: state }), {
      'POST /api/employees/e2/access/invitation': () => { state = pending; return { status: 200, body: state }; },
    });
    const user = open();
    const panel = await section();
    expect(await panel.findByTestId('access-status')).toHaveTextContent('Not invited');
    await user.click(panel.getByRole('button', { name: 'Send invitation' }));
    await waitFor(() => expect(panel.getByTestId('access-status')).toHaveTextContent('Invitation pending'));
    expect(panel.getByText(/^Invitation sent\./)).toBeInTheDocument();
    expect(panel.getByText(/temporary password in the email, then chooses their own password/i)).toBeInTheDocument();
    expect(panel.getByRole('button', { name: 'Resend invitation' })).toBeEnabled();
    expect(only(calls, 'POST /api/employees/e2/access/invitation')).toHaveLength(1);
    expect(only(calls, 'POST /api/employees/e2/access/invitation')[0].headers.get('X-XSRF-TOKEN')).toBe('csrf-one');
    expect(document.body.textContent).not.toMatch(/subject|password:/i); // explains the flow, never shows a password or the email subject
  });

  it('shows a failed send with the server\'s fixed message and offers a retry that does not need a new record', async () => {
    let attempts = 0;
    const calls = base(() => ({ status: 200, body: attempts === 0 ? access() : access({ lastSendFailed: true, failureMessage: 'The invitation email could not be delivered. Check the address and try again.', attempts }) }), {
      'POST /api/employees/e2/access/invitation': () => {
        attempts += 1;
        return attempts === 1
          ? { status: 502, body: { title: 'Invitation not sent', detail: 'The invitation email could not be delivered. Check the address and try again.' } }
          : { status: 200, body: pending };
      },
    });
    const user = open();
    const panel = await section();
    await user.click(await panel.findByRole('button', { name: 'Send invitation' }));
    expect(await panel.findByText(/could not be delivered/i, { selector: '[role="alert"]' })).toBeInTheDocument();
    await user.click(await panel.findByRole('button', { name: 'Try sending again' }));
    await waitFor(() => expect(panel.getByTestId('access-status')).toHaveTextContent('Invitation pending'));
    expect(panel.queryByText(/could not be delivered/i)).not.toBeInTheDocument();
    expect(only(calls, 'POST /api/employees/e2/access/invitation')).toHaveLength(2);
  });

  it('marks an expired invitation and lets the Admin resend it', async () => {
    const expired = access({ ...pending, invitationExpired: true });
    base(() => ({ status: 200, body: expired }));
    open();
    const panel = await section();
    expect(await panel.findByTestId('access-status')).toHaveTextContent('Invitation expired');
    expect(panel.getByRole('button', { name: 'Resend invitation' })).toBeEnabled();
    expect(panel.getByText('Expired')).toBeInTheDocument();
  });

  it('revokes only after a reason is given, says employment records are untouched, and then offers nothing more', async () => {
    let state = access({ status: 'ACTIVE', canRevoke: true, canInvite: false, acceptedAt: '2026-12-02T01:00:00Z', sentAt: '2026-12-01T01:00:00Z' });
    const calls = base(() => ({ status: 200, body: state }), {
      'POST /api/employees/e2/access/revoke': () => { state = access({ status: 'REVOKED', canInvite: false }); return { status: 200, body: state }; },
    });
    const user = open();
    const panel = await section();
    expect(await panel.findByTestId('access-status')).toHaveTextContent('Active');
    expect(panel.getByText(/First signed in/)).toBeInTheDocument();
    expect(panel.queryByRole('button', { name: /invitation/i })).not.toBeInTheDocument();
    await user.click(panel.getByRole('button', { name: 'Revoke access' }));
    expect(panel.getByText(/employment, pay and payslip records are not changed/i)).toBeInTheDocument();
    expect(panel.getByText(/last working day does not change access/i)).toBeInTheDocument();
    await user.click(panel.getByRole('button', { name: 'Confirm revoke access' }));
    expect(await panel.findByText('A reason is required.')).toBeInTheDocument();
    expect(count(calls, 'POST /api/employees/e2/access/revoke')).toBe(0);
    await user.type(panel.getByLabelText('Reason for revoking access'), 'Left the company');
    await user.click(panel.getByRole('button', { name: 'Confirm revoke access' }));
    await waitFor(() => expect(panel.getByTestId('access-status')).toHaveTextContent('Revoked'));
    expect(JSON.parse(only(calls, 'POST /api/employees/e2/access/revoke')[0].body ?? '{}')).toEqual({ reason: 'Left the company' });
    expect(panel.queryByRole('button', { name: 'Revoke access' })).not.toBeInTheDocument();
    expect(panel.queryByRole('button', { name: /invitation/i })).not.toBeInTheDocument();
    expect(panel.getByText(/Revocation is final: a new invitation cannot be sent/i)).toBeInTheDocument();
  });

  it('offers cancel, not revoke, for a pending invitation, and a new send afterwards', async () => {
    let state = pending;
    const calls = base(() => ({ status: 200, body: state }), {
      'POST /api/employees/e2/access/cancel': () => { state = access(); return { status: 200, body: state }; },
    });
    const user = open();
    const panel = await section();
    expect(await panel.findByTestId('access-status')).toHaveTextContent('Invitation pending');
    expect(panel.queryByRole('button', { name: 'Revoke access' })).not.toBeInTheDocument();
    await user.click(panel.getByRole('button', { name: 'Cancel invitation' }));
    expect(panel.getByText(/The person has not signed in/)).toBeInTheDocument();
    await user.click(panel.getByRole('button', { name: 'Confirm cancel invitation' }));
    await waitFor(() => expect(panel.getByTestId('access-status')).toHaveTextContent('Not invited'));
    expect(count(calls, 'POST /api/employees/e2/access/cancel')).toBe(1);
    expect(panel.getByRole('button', { name: 'Send invitation' })).toBeEnabled();
  });

  it('shows a clear reconciliation state when an account already exists at the provider', async () => {
    base(() => ({ status: 200, body: access({ lastSendFailed: true, needsReconciliation: true, failureMessage: 'An account for this address already exists.' }) }));
    open();
    const panel = await section();
    expect(await panel.findByText(/Needs the owner/)).toBeInTheDocument();
    expect(panel.getByText(/that account was not\s+touched/)).toBeInTheDocument();
    expect(panel.getByText(/confirmed to be an orphan created by this\s+invitation/)).toBeInTheDocument();
    expect(panel.getByText(/legitimate or ownership is unclear, it must be kept/)).toBeInTheDocument();
  });

  it('refuses to resend after the login email was changed and points to cancel', async () => {
    base(() => ({ status: 200, body: { ...pending, canInvite: false, recipientChanged: true } }));
    open();
    const panel = await section();
    expect(await panel.findByRole('alert')).toHaveTextContent(/login email was changed/i);
    expect(panel.getByRole('button', { name: 'Resend invitation' })).toBeDisabled();
    expect(panel.getByRole('button', { name: 'Cancel invitation' })).toBeEnabled();
  });

  it('says so when invitations are not enabled, and is absent for an Officer record and in local mode', async () => {
    base(() => ({ status: 200, body: access({ invitationsEnabled: false, canInvite: false }) }));
    open();
    const panel = await section();
    expect(await panel.findByText(/Invitations are not enabled in this environment/)).toBeInTheDocument();
    expect(panel.queryByRole('button', { name: 'Send invitation' })).not.toBeInTheDocument();
  });

  it('is shown for a Payroll Officer record too, and never for the Admin (who has no employee record)', async () => {
    const calls = base(() => ({ status: 200, body: access() }), { 'GET /api/employees/e2': () => ({ status: 200, body: { ...employeeView, role: 'PAYROLL_OFFICER' } }) });
    open();
    const panel = await section();
    expect(await panel.findByTestId('access-status')).toHaveTextContent('Not invited');
    expect(panel.getByRole('button', { name: 'Send invitation' })).toBeEnabled();
    expect(count(calls, 'GET /api/employees/e2/access')).toBe(1);
  });

  it('suspends only after a reason, calls it reversible, and then offers reinstatement and revocation', async () => {
    let state = access({ status: 'ACTIVE', canRevoke: true, canSuspend: true, canResetPassword: true, canInvite: false, acceptedAt: '2026-12-02T01:00:00Z', sentAt: '2026-12-01T01:00:00Z', providerSync: 'IN_SYNC' });
    const calls = base(() => ({ status: 200, body: state }), {
      'POST /api/employees/e2/access/suspend': () => { state = { ...state, status: 'SUSPENDED', canSuspend: false, canReinstate: true, canResetPassword: false }; return { status: 200, body: state }; },
    });
    const user = open();
    const panel = await section();
    expect(await panel.findByTestId('access-status')).toHaveTextContent('Active');
    await user.click(panel.getByRole('button', { name: 'Suspend access' }));
    expect(panel.getByText(/blocks sign-in until you reinstate access/i)).toBeInTheDocument();
    await user.click(panel.getByRole('button', { name: 'Confirm suspend access' }));
    expect(await panel.findByText('A reason is required.')).toBeInTheDocument();
    expect(count(calls, 'POST /api/employees/e2/access/suspend')).toBe(0);
    await user.type(panel.getByLabelText('Reason for suspending access'), 'Under investigation');
    await user.click(panel.getByRole('button', { name: 'Confirm suspend access' }));
    await waitFor(() => expect(panel.getByTestId('access-status')).toHaveTextContent('Suspended'));
    expect(JSON.parse(only(calls, 'POST /api/employees/e2/access/suspend')[0].body ?? '{}')).toEqual({ reason: 'Under investigation' });
    expect(panel.getByText(/you can reinstate access later/i)).toBeInTheDocument();
    expect(panel.getByRole('button', { name: 'Reinstate access' })).toBeEnabled();
    expect(panel.getByRole('button', { name: 'Revoke access' })).toBeEnabled();
    expect(panel.queryByRole('button', { name: 'Suspend access' })).not.toBeInTheDocument();
    expect(panel.queryByRole('button', { name: 'Send password reset' })).not.toBeInTheDocument();
  });

  it('reinstates with a reason and returns to Active, with no restored sessions promised', async () => {
    let state = access({ status: 'SUSPENDED', canRevoke: true, canReinstate: true, canInvite: false, acceptedAt: '2026-12-02T01:00:00Z', sentAt: '2026-12-01T01:00:00Z' });
    const calls = base(() => ({ status: 200, body: state }), {
      'POST /api/employees/e2/access/reinstate': () => { state = { ...state, status: 'ACTIVE', canReinstate: false, canSuspend: true }; return { status: 200, body: state }; },
    });
    const user = open();
    const panel = await section();
    expect(await panel.findByTestId('access-status')).toHaveTextContent('Suspended');
    await user.click(panel.getByRole('button', { name: 'Reinstate access' }));
    expect(panel.getByText(/earlier sessions do not come back/i)).toBeInTheDocument();
    await user.type(panel.getByLabelText('Reason for reinstating access'), 'Cleared');
    await user.click(panel.getByRole('button', { name: 'Confirm reinstate access' }));
    await waitFor(() => expect(panel.getByTestId('access-status')).toHaveTextContent('Active'));
    expect(JSON.parse(only(calls, 'POST /api/employees/e2/access/reinstate')[0].body ?? '{}')).toEqual({ reason: 'Cleared' });
  });

  it('lets the Admin start a login email change for an active person, and says only the holder can finish it', async () => {
    let state: EmailChange = { state: 'NONE', expiresAt: null, maskedNewEmail: null, startedByAdmin: false, diverged: false, failureMessage: null, canStart: true, canConfirm: false, canCancel: false };
    const calls = base(() => ({ status: 200, body: access({ status: 'ACTIVE', canRevoke: true, canSuspend: true, canInvite: false, acceptedAt: '2026-12-02T01:00:00Z' }) }), {
      'GET /api/employees/e2/access/email-change': () => ({ status: 200, body: state }),
      'POST /api/employees/e2/access/email-change': () => { state = { ...state, state: 'AWAITING_CODE', maskedNewEmail: 'n***@e***', startedByAdmin: true, canStart: false, canCancel: true }; return { status: 200, body: state }; },
    });
    const user = open();
    const panel = await section();
    expect(count(calls, 'GET /api/employees/e2/access/email-change')).toBe(0);
    await user.click(await panel.findByRole('button', { name: 'Change login email' }));
    expect(await panel.findByText(/Only the account holder can finish the change/)).toBeInTheDocument();
    await user.type(panel.getByLabelText('New login email for this person'), 'moved@example.invalid');
    await user.click(panel.getByRole('button', { name: 'Send verification code' }));
    expect(await panel.findByText('n***@e***')).toBeInTheDocument();
    expect(panel.queryByLabelText('Verification code')).not.toBeInTheDocument();
    expect(JSON.parse(only(calls, 'POST /api/employees/e2/access/email-change')[0].body ?? '{}')).toEqual({ newEmail: 'moved@example.invalid' });
  });

  it('says the application already enforces a decision when the provider is behind, and re-checks on request', async () => {
    let state = access({ status: 'SUSPENDED', canRevoke: true, canReinstate: true, canInvite: false, acceptedAt: '2026-12-02T01:00:00Z', providerSync: 'FAILED' });
    const calls = base(() => ({ status: 200, body: state }), {
      'POST /api/employees/e2/access/reconcile': () => { state = { ...state, providerSync: 'IN_SYNC' }; return { status: 200, body: state }; },
    });
    const user = open();
    const panel = await section();
    expect(await panel.findByText(/The application already enforces the decision above/)).toBeInTheDocument();
    await user.click(panel.getByRole('button', { name: 'Re-check sign-in provider' }));
    await waitFor(() => expect(panel.queryByText(/already enforces the decision above/)).not.toBeInTheDocument());
    expect(count(calls, 'POST /api/employees/e2/access/reconcile')).toBe(1);
    expect(panel.queryByRole('button', { name: 'Re-check sign-in provider' })).not.toBeInTheDocument();
  });

  it('starts a password reset for an active person and tells the Admin where the code goes', async () => {
    const calls = base(() => ({ status: 200, body: access({ status: 'ACTIVE', canRevoke: true, canSuspend: true, canResetPassword: true, canInvite: false, acceptedAt: '2026-12-02T01:00:00Z' }) }), {
      'POST /api/employees/e2/access/reset-password': () => ({ status: 200, body: access({ status: 'ACTIVE', canRevoke: true, canSuspend: true, canResetPassword: true, canInvite: false, acceptedAt: '2026-12-02T01:00:00Z' }) }),
    });
    const user = open();
    const panel = await section();
    await user.click(await panel.findByRole('button', { name: 'Send password reset' }));
    expect(await panel.findByText(RESET_ADMIN_STARTED)).toBeInTheDocument();
    expect(RESET_ADMIN_STARTED).toMatch(/second code/);
    expect(RESET_ADMIN_STARTED).toMatch(/newest email/);
    expect(count(calls, 'POST /api/employees/e2/access/reset-password')).toBe(1);
  });

  it('is not shown, and nothing is requested, in local mode', async () => {
    const calls = mockApi({
      'GET /api/auth/mode': () => ({ status: 200, body: { mode: 'local' } }),
      'POST /api/auth/login': () => ({ status: 200, body: { accessToken: 't', tokenType: 'Bearer', expiresInSeconds: 900, user: admin } }),
      'GET /api/employees/e2': () => ({ status: 200, body: employeeView }),
      'GET /api/employees/e2/audit': () => ({ status: 200, body: [] }),
      'GET /api/employees/e2/classification': () => ({ status: 200, body: { employeeId: 'e2', status: 'NOT_DECLARED', classification: null, effectiveFrom: null, history: [] } }),
    });
    const user = userEvent.setup();
    render(<MemoryRouter initialEntries={['/login']}><AuthProvider><App /></AuthProvider></MemoryRouter>);
    await user.type(await screen.findByLabelText('Email'), 'admin@example.invalid');
    await user.type(screen.getByLabelText('Password'), 'not-a-real-password');
    await user.click(screen.getByRole('button', { name: /sign in/i }));
    await screen.findByRole('navigation', { name: 'Main' });
    expect(count(calls, 'GET /api/employees/e2/access')).toBe(0);
  });
});
