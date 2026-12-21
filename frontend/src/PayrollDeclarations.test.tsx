import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { OwnPayrollDeclarations, PayrollDeclarationsSection } from './pages/PayrollDeclarations';
import { mockApi, only, type Handler } from './test-harness';

const none = (id: string) => ({ employeeId: id, status: 'NOT_DECLARED', current: null, history: [] });
const acts = { employeeId: 'e2', acts: [
  { act: 'ACT_4', status: 'NOT_DECLARED', current: null, history: [] },
  { act: 'ACT_800', status: 'NOT_DECLARED', current: null, history: [] },
] };
const routes = (extra: Record<string, Handler> = {}) => mockApi({
  'GET /api/employees/e2/jurisdiction': () => ({ status: 200, body: none('e2') }),
  'GET /api/employees/e2/tax-declaration': () => ({ status: 200, body: none('e2') }),
  'GET /api/employees/e2/contribution-history': () => ({ status: 200, body: acts }),
  ...extra,
});
const show = (canEdit: boolean) => render(<MemoryRouter><PayrollDeclarationsSection employeeId="e2" canEdit={canEdit} /></MemoryRouter>);

afterEach(() => vi.unstubAllGlobals());

describe('payroll declarations', () => {
  it('shows "Not declared" for all three and tells the reader what it blocks', async () => {
    routes();
    show(true);
    expect(await screen.findByText(/until a work jurisdiction is declared/i)).toBeInTheDocument();
    expect(screen.getByText(/until a tax declaration is recorded/i)).toBeInTheDocument();
    expect(screen.getByRole('heading', { name: 'Act 4 (SOCSO)' })).toBeInTheDocument();
    expect(screen.getByRole('heading', { name: 'Act 800 (EIS)' })).toBeInTheDocument();
  });

  it('is read-only without the Admin: no forms, and the reader is told why', async () => {
    routes();
    show(false);
    await screen.findByText(/Only the Admin can declare a work jurisdiction/);
    expect(screen.queryByRole('button', { name: /declare work jurisdiction|record tax declaration|declare contribution history/i })).toBeNull();
  });

  it('validates locally, then posts the jurisdiction with a trimmed reason', async () => {
    const posts = routes({
      'POST /api/employees/e2/jurisdiction': () => ({ status: 201, body: none('e2') }),
    });
    const user = userEvent.setup();
    show(true);
    await user.click(await screen.findByRole('button', { name: 'Declare work jurisdiction' }));
    expect(await screen.findByText('Choose the work jurisdiction.')).toBeInTheDocument();
    expect(screen.getByText('A reason is required.')).toBeInTheDocument();
    expect(only(posts, 'POST /api/employees/e2/jurisdiction')).toHaveLength(0);

    await user.selectOptions(screen.getByLabelText('Work jurisdiction', { selector: '#jur-value' }), 'SELANGOR');
    await user.type(screen.getByLabelText('Effective from', { selector: '#jur-from' }), '2026-01-01');
    await user.type(screen.getByLabelText('Reason', { selector: '#jur-reason' }), '  Moved to the Shah Alam office  ');
    await user.click(screen.getByRole('button', { name: 'Declare work jurisdiction' }));
    await waitFor(() => expect(only(posts, 'POST /api/employees/e2/jurisdiction')).toHaveLength(1));
    expect(JSON.parse(only(posts, 'POST /api/employees/e2/jurisdiction')[0].body!)).toEqual({
      jurisdiction: 'SELANGOR', effectiveFrom: '2026-01-01', reason: 'Moved to the Shah Alam office' });
  });

  it('sends every tax item explicitly, defaulting to a stated "Not declared", and shows the server\'s contradiction error', async () => {
    const posts = routes({
      'POST /api/employees/e2/tax-declaration': () => ({ status: 400, body: { title: 'Invalid', detail: 'Category 1 cannot be combined with declared dependants.', errors: { category1: 'Category 1 cannot be combined with declared dependants.' } } }),
    });
    const user = userEvent.setup();
    show(true);
    await user.type(await screen.findByLabelText('Effective from', { selector: '#tax-from' }), '2026-01-01');
    await user.type(screen.getByLabelText('Reason', { selector: '#tax-reason' }), 'Employee form received');
    await user.selectOptions(screen.getByLabelText('Category 1 (single, individual deduction only)'), 'YES');
    await user.selectOptions(screen.getByLabelText('Dependants'), 'YES');
    await user.click(screen.getByRole('button', { name: 'Record tax declaration' }));
    await waitFor(() => expect(only(posts, 'POST /api/employees/e2/tax-declaration')).toHaveLength(1));
    const body = JSON.parse(only(posts, 'POST /api/employees/e2/tax-declaration')[0].body!);
    expect(body).toMatchObject({ taxResidency: 'NOT_DECLARED', category1: 'YES', dependants: 'YES', zakat: 'NOT_DECLARED', specialTaxRegime: 'NOT_DECLARED' });
    expect(Object.keys(body)).toHaveLength(13);
    expect((await screen.findAllByText('Category 1 cannot be combined with declared dependants.')).length).toBeGreaterThan(0);
  });

  it('requires a first date unless "no prior contribution" is chosen, and posts exactly one of them', async () => {
    const posts = routes({
      'POST /api/employees/e2/contribution-history': () => ({ status: 201, body: acts }),
    });
    const user = userEvent.setup();
    show(true);
    await user.selectOptions(await screen.findByLabelText('Prior contributions'), 'some');
    await user.type(screen.getByLabelText('Effective from', { selector: '#con-from' }), '2026-01-01');
    await user.type(screen.getByLabelText('Reason', { selector: '#con-reason' }), 'Declared on joining');
    await user.click(screen.getByRole('button', { name: 'Declare contribution history' }));
    expect(await screen.findByText(/Enter the first contribution date/)).toBeInTheDocument();
    expect(only(posts, 'POST /api/employees/e2/contribution-history')).toHaveLength(0);
    await user.selectOptions(screen.getByLabelText('Prior contributions'), 'none');
    await user.click(screen.getByRole('button', { name: 'Declare contribution history' }));
    await waitFor(() => expect(only(posts, 'POST /api/employees/e2/contribution-history')).toHaveLength(1));
    expect(JSON.parse(only(posts, 'POST /api/employees/e2/contribution-history')[0].body!)).toMatchObject({
      act: 'ACT_4', noPriorContribution: true, firstContributionDate: null });
  });

  it('the employee\'s own view reads only /api/me and never offers a form', async () => {
    const calls = mockApi({
      'GET /api/me/jurisdiction': () => ({ status: 200, body: { employeeId: 'e2', status: 'DECLARED',
        current: { id: 'j1', effectiveFrom: '2026-01-01', jurisdiction: 'KUALA_LUMPUR', reason: 'Head office', createdAt: '2026-01-01T00:00:00Z' }, history: [
          { id: 'j1', effectiveFrom: '2026-01-01', jurisdiction: 'KUALA_LUMPUR', reason: 'Head office', createdAt: '2026-01-01T00:00:00Z' }] } }),
      'GET /api/me/tax-declaration': () => ({ status: 200, body: none('e2') }),
      'GET /api/me/contribution-history': () => ({ status: 200, body: acts }),
    });
    render(<MemoryRouter><OwnPayrollDeclarations /></MemoryRouter>);
    expect((await screen.findAllByText('Kuala Lumpur')).length).toBeGreaterThan(0);
    expect(screen.queryByRole('button')).toBeNull();
    expect(calls.every((c) => c.key.startsWith('GET /api/me/'))).toBe(true);
  });
});
