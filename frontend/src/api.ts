import type {
  SessionTiming,
  EmailChange,
  AllocationHistoryEntry,
  AllocationRow,
  ApprovalsView,
  Balance,
  CalendarYearView,
  ClassificationView,
  Holiday,
  HolidayType,
  MandatoryKind,
  SystemInfo,
  LeavePreview,
  LeaveRequestView,
  LeaveType,
  AdminEmployeeView,
  AuditEntry,
  CreatedEmployee,
  EmployeeAccess,
  EmployeeSummary,
  LoginResponse,
  Me,
  OfficerEmployeeView,
  OvertimeApprovalView,
  OvertimeApprovalsView,
  OvertimeEntryView,
  PageView,
  BindingResult,
  CompanyJurisdiction,
  ContributionHistoryView,
  JurisdictionView,
  TaxProfileView,
  ForfeiturePolicy,
  GlossaryStatus,
  PayrollEmployeeBreakdown,
  PayrollSettings,
  NotificationItem,
  NotificationList,
  OwnPayslip,
  OwnPayslipList,
  PayslipChange,
  PayslipExplanation,
  PayrollComparison,
  PayrollReadiness,
  PayrollRevisions,
  SubstituteHoliday,
  PayrollRunAction,
  PayrollCompanyChange,
  PayrollRunDetail,
  PayrollRunList,
  PayrollDeclaration,
  SelfProfileView,
  CalculatorComparison,
  CalculatorDefaults,
  CalculatorScenario,
  ReviewAnswer,
  ReviewOptions,
  ReviewRequest,
} from './types';

import { ApiError, background, idempotent, json, request, requestBlob, setAccessToken, setUnauthorizedHandler } from './http';

export { ApiError, setAccessToken, setUnauthorizedHandler };
export type { Downloaded } from './http';

function expectAttempt(init: RequestInit, marker?: string | null): RequestInit {
  if (!marker) return init;
  const headers = new Headers(init.headers);
  headers.set('X-Expected-Attempt', marker);
  return { ...init, headers };
}

export const api = {
  /** The backend's own statement of how users sign in; the SPA never infers it. */
  authMode: () => request<{ mode: string }>('/auth/mode'),
  /** Hosted mode: the signed-in user for the session cookie (401 when there is none). */
  sessionMe: (signal?: AbortSignal) => request<Me>('/auth/me', { signal }),
  /** Hosted mode: CSRF-protected; resolves with the provider logout URL only after the session was revoked. */
  /** When this session ends (idle and absolute). Never counts as activity. */
  sessionTiming: () => request<SessionTiming>('/auth/session', background()),
  /** "Stay signed in": an explicit sign of activity. It cannot extend the absolute end. */
  sessionActivity: () => request<SessionTiming>('/auth/activity', { method: 'POST' }),
  /** `expectedAttempt`, on a repeated sign-out: the server changes nothing if the browser's marker is no longer that one. */
  hostedLogout: (signal?: AbortSignal, expectedAttempt?: string | null) =>
    request<{ logoutUrl?: string }>('/auth/logout', expectAttempt({ method: 'POST', signal }, expectedAttempt), { resendAfterCsrfRefusal: false }),
  /**
   * Hosted mode, without an app session: the server-configured provider logout URL. Read-only and never counts as activity; 409 while an
   * app session is live. It takes no input, so no destination can come from the browser.
   */
  providerLogout: (expectedAttempt?: string | null) =>
    request<{ logoutUrl?: string }>('/auth/hosted/provider-logout', expectAttempt(background(), expectedAttempt)),
  login: (email: string, password: string) =>
    request<LoginResponse>('/auth/login', { method: 'POST', ...json({ email, password }) }),
  me: () => request<Me>('/me'),
  profile: () => request<SelfProfileView>('/me/profile'),
  listEmployees: (q: string, page: number, size: number) => {
    const params = new URLSearchParams({ page: String(page), size: String(size) });
    if (q.trim()) params.set('q', q.trim());
    return request<PageView<EmployeeSummary>>(`/employees?${params.toString()}`);
  },
  getEmployee: (id: string) => request<AdminEmployeeView | OfficerEmployeeView>(`/employees/${id}`),
  createEmployee: (body: Record<string, unknown>) =>
    request<CreatedEmployee>('/employees', { method: 'POST', ...json(body) }),
  updateEmployee: (id: string, body: Record<string, unknown>) =>
    request<AdminEmployeeView>(`/employees/${id}`, { method: 'PUT', ...json(body) }),
  addSalary: (id: string, body: Record<string, unknown>) =>
    request<AdminEmployeeView>(`/employees/${id}/salary-versions`, { method: 'POST', ...json(body) }),
  audit: (id: string) => request<AuditEntry[]>(`/employees/${id}/audit`),
  /** Hosted mode, Admin only: whether an Employee can sign in, and whether an invitation is pending, expired or revoked. */
  employeeAccess: (id: string) => request<EmployeeAccess>(`/employees/${id}/access`),
  /** Sends or re-sends the invitation. Safe to repeat: it never makes a second account or link. */
  inviteEmployee: (id: string) => request<EmployeeAccess>(`/employees/${id}/access/invitation`, { method: 'POST' }),
  /** Ends a PENDING invitation (never signed in) so a new one can be sent, for example to a corrected address. */
  cancelEmployeeInvitation: (id: string) => request<EmployeeAccess>(`/employees/${id}/access/cancel`, { method: 'POST', ...json({}) }),
  /** Ends the Employee's sign-in access and every live session. Employment and payroll records are not changed. */
  revokeEmployeeAccess: (id: string, reason: string) =>
    request<EmployeeAccess>(`/employees/${id}/access/revoke`, { method: 'POST', ...json({ reason }) }),
  jurisdiction: (id: string) => request<JurisdictionView>(`/employees/${id}/jurisdiction`),
  myJurisdiction: () => request<JurisdictionView>('/me/jurisdiction'),
  declareJurisdiction: (id: string, body: Record<string, unknown>) => request<JurisdictionView>(`/employees/${id}/jurisdiction`, { method: 'POST', ...json(body) }),
  taxProfile: (id: string) => request<TaxProfileView>(`/employees/${id}/tax-declaration`),
  myTaxProfile: () => request<TaxProfileView>('/me/tax-declaration'),
  declareTaxProfile: (id: string, body: Record<string, unknown>) => request<TaxProfileView>(`/employees/${id}/tax-declaration`, { method: 'POST', ...json(body) }),
  contributionHistory: (id: string) => request<ContributionHistoryView>(`/employees/${id}/contribution-history`),
  myContributionHistory: () => request<ContributionHistoryView>('/me/contribution-history'),
  declareContributionHistory: (id: string, body: Record<string, unknown>) =>
    request<ContributionHistoryView>(`/employees/${id}/contribution-history`, { method: 'POST', ...json(body) }),
  /** Reversible: ends every application session at once and blocks sign-in until reinstated. Employment and payroll records are not changed. */
  suspendEmployeeAccess: (id: string, reason: string) => request<EmployeeAccess>(`/employees/${id}/access/suspend`, { method: 'POST', ...json({ reason }) }),
  reinstateEmployeeAccess: (id: string, reason: string) => request<EmployeeAccess>(`/employees/${id}/access/reinstate`, { method: 'POST', ...json({ reason }) }),
  resetEmployeePassword: (id: string) => request<EmployeeAccess>(`/employees/${id}/access/reset-password`, { method: 'POST', ...json({}) }),
  reconcileEmployeeAccess: (id: string) => request<EmployeeAccess>(`/employees/${id}/access/reconcile`, { method: 'POST', ...json({}) }),
  myEmailChange: () => request<EmailChange>('/account/email-change'),
  startMyEmailChange: (newEmail: string) => request<EmailChange>('/account/email-change', { method: 'POST', ...json({ newEmail }) }),
  confirmMyEmailChange: (code: string) => request<EmailChange>('/account/email-change/confirm', { method: 'POST', ...json({ code }) }),
  cancelMyEmailChange: () => request<EmailChange>('/account/email-change/cancel', { method: 'POST', ...json({}) }),
  reconcileMyEmailChange: () => request<EmailChange>('/account/email-change/reconcile', { method: 'POST', ...json({}) }),
  employeeEmailChange: (id: string) => request<EmailChange>(`/employees/${id}/access/email-change`),
  startEmployeeEmailChange: (id: string, newEmail: string) => request<EmailChange>(`/employees/${id}/access/email-change`, { method: 'POST', ...json({ newEmail }) }),
  cancelEmployeeEmailChange: (id: string) => request<EmailChange>(`/employees/${id}/access/email-change/cancel`, { method: 'POST', ...json({}) }),
  reconcileEmployeeEmailChange: (id: string) => request<EmailChange>(`/employees/${id}/access/email-change/reconcile`, { method: 'POST', ...json({}) }),
  myClassification: () => request<ClassificationView>('/me/classification'),
  classification: (id: string) => request<ClassificationView>(`/employees/${id}/classification`),
  declareClassification: (id: string, body: Record<string, unknown>) =>
    request<ClassificationView>(`/employees/${id}/classification`, { method: 'POST', ...json(body) }),

  // Phase 2
  holidays: (year: number) => request<Holiday[]>(`/leave/holidays?year=${year}`),
  addHoliday: (date: string, name: string, type: HolidayType, mandatoryKind: MandatoryKind | null) =>
    request<Holiday>('/leave/holidays', { method: 'POST', ...json({ date, name, type, mandatoryKind }) }),
  changeHoliday: (h: Holiday, date: string, name: string) =>
    request<Holiday>(`/leave/holidays/${h.id}`, {
      method: 'PUT',
      ...json({ date, name, version: h.version, type: h.type, mandatoryKind: h.mandatoryKind }),
    }),
  classifyHoliday: (h: Holiday, type: HolidayType, mandatoryKind: MandatoryKind | null) =>
    request<Holiday>(`/leave/holidays/${h.id}/classify`, { method: 'POST', ...json({ type, mandatoryKind, version: h.version }) }),
  systemInfo: () => request<SystemInfo>('/system/info'),
  removeHoliday: (h: Holiday) =>
    request<void>(`/leave/holidays/${h.id}?version=${h.version}`, { method: 'DELETE' }),
  calendarYear: (year: number) => request<CalendarYearView>(`/leave/calendar-years/${year}`),
  completeCalendarYear: (year: number, noticeConfirmed: boolean) =>
    request<CalendarYearView>(`/leave/calendar-years/${year}/complete`, { method: 'POST', ...json({ noticeConfirmed }) }),
  reopenCalendarYear: (year: number, reason: string) =>
    request<CalendarYearView>(`/leave/calendar-years/${year}/reopen`, { method: 'POST', ...json({ reason }) }),
  allocations: (year: number) => request<AllocationRow[]>(`/leave/allocations?year=${year}`),
  setAllocation: (employeeId: string, year: number, entitlementDays: number, reason: string, expectedVersion: number | null) =>
    request<Balance>(`/leave/allocations/${employeeId}/${year}`, {
      method: 'PUT',
      ...json({ entitlementDays, reason, expectedVersion }),
    }),
  allocationHistory: (employeeId: string, year: number) =>
    request<AllocationHistoryEntry[]>(`/leave/allocations/${employeeId}/${year}/history`),
  myBalance: (year: number) => request<Balance>(`/leave/my/balance?year=${year}`),
  myLeave: () => request<LeaveRequestView[]>('/leave/my/requests'),
  previewLeave: (leaveType: LeaveType, startDate: string, endDate: string) =>
    request<LeavePreview>(`/leave/preview?${new URLSearchParams({ leaveType, startDate, endDate }).toString()}`),
  submitLeave: (leaveType: LeaveType, startDate: string, endDate: string, reason: string) =>
    request<LeaveRequestView>('/leave/requests', { method: 'POST', ...json({ leaveType, startDate, endDate, reason }) }),
  cancelLeave: (id: string) => request<LeaveRequestView>(`/leave/requests/${id}/cancel`, { method: 'POST' }),
  approvals: (status: 'PENDING' | 'ALL') => request<ApprovalsView>(`/approvals?status=${status}`),
  approve: (id: string, reason: string) =>
    request<LeaveRequestView>(`/approvals/${id}/approve`, { method: 'POST', ...json({ reason }) }),
  reject: (id: string, reason: string) =>
    request<LeaveRequestView>(`/approvals/${id}/reject`, { method: 'POST', ...json({ reason }) }),

  // Overtime
  myOvertime: () => request<OvertimeEntryView[]>('/overtime/my/requests'),
  submitOvertime: (workDate: string, minutes: number, reason: string) =>
    request<OvertimeEntryView>('/overtime/requests', { method: 'POST', ...json({ workDate, minutes, reason }) }),
  overtimeApprovals: (status: 'PENDING' | 'ALL') => request<OvertimeApprovalsView>(`/overtime/approvals?status=${status}`),
  approveOvertime: (id: string, reason: string) =>
    request<OvertimeApprovalView>(`/overtime/approvals/${id}/approve`, { method: 'POST', ...json({ reason }) }),
  rejectOvertime: (id: string, reason: string) =>
    request<OvertimeApprovalView>(`/overtime/approvals/${id}/reject`, { method: 'POST', ...json({ reason }) }),

  // Payroll (Step 13: run list, readiness and the two declarations; the lifecycle transitions come later)
  payrollRuns: () => request<PayrollRunList>('/payroll/runs'),
  payrollChange: (month: string, comparisonMonth: string) => request<PayrollCompanyChange>(`/payroll/runs/${month}/change-from/${comparisonMonth}`),
  payrollRun: (month: string) => request<PayrollRunDetail>(`/payroll/runs/${month}`),
  payrollReadiness: (month: string) => request<PayrollReadiness>(`/payroll/runs/${month}/readiness`),
  preparePayrollRun: (month: string, intendedPaymentDate: string, key?: string) =>
    request<PayrollRunAction>(`/payroll/runs/${month}`, idempotent({ method: 'POST', ...json({ intendedPaymentDate }) }, key)),
  calculatePayrollRun: (month: string, key?: string) =>
    request<PayrollRunAction>(`/payroll/runs/${month}/calculate`, idempotent({ method: 'POST' }, key)),
  declareMonthEndInputs: (month: string) =>
    request<PayrollDeclaration>(`/payroll/runs/${month}/declarations/month-end-inputs`, { method: 'POST' }),
  declareUnsupportedWageItems: (month: string) =>
    request<PayrollDeclaration>(`/payroll/runs/${month}/declarations/unsupported-wage-items`, { method: 'POST' }),
  payrollCsv: (month: string) => requestBlob(`/payroll/runs/${month}/summary.csv`),

  // Payroll lifecycle (Step 14). Every transition requires an Idempotency-Key, supplied by the caller's ActionKey.
  submitPayrollRun: (month: string, key: string) =>
    request<PayrollRunAction>(`/payroll/runs/${month}/submit`, idempotent({ method: 'POST' }, key)),
  sendBackPayrollRun: (month: string, reason: string, key: string) =>
    request<PayrollRunAction>(`/payroll/runs/${month}/send-back`, idempotent({ method: 'POST', ...json({ reason }) }, key)),
  approvePayrollRun: (month: string, reviewedRevisionNo: number, key: string) =>
    request<PayrollRunAction>(`/payroll/runs/${month}/approve`, idempotent({ method: 'POST', ...json({ reviewedRevisionNo }) }, key)),
  reopenPayrollRun: (month: string, reason: string, key: string) =>
    request<PayrollRunAction>(`/payroll/runs/${month}/reopen`, idempotent({ method: 'POST', ...json({ reason }) }, key)),
  recordPayrollPayment: (month: string, actualPaymentDate: string, reference: string, key: string) =>
    request<PayrollRunAction>(`/payroll/runs/${month}/record-payment`,
      idempotent({ method: 'POST', ...json({ actualPaymentDate, reference: reference.trim() || null }) }, key)),
  payrollRevisions: (month: string) => request<PayrollRevisions>(`/payroll/runs/${month}/revisions`),
  comparePayrollRevisions: (month: string, a: number, b: number) =>
    request<PayrollComparison>(`/payroll/runs/${month}/compare/${a}/${b}`),

  // Calendar: binding and optional holidays; substitute days
  recordBindingFederal: (date: string, name: string, confirmed: boolean) =>
    request<BindingResult>('/leave/holidays/binding-federal', { method: 'POST', ...json({ date, name, confirmed }) }),
  adoptOptionalHoliday: (date: string, name: string, confirmed: boolean) =>
    request<BindingResult>('/leave/holidays/optional-adoption', { method: 'POST', ...json({ date, name, confirmed }) }),
  substituteHolidays: (status?: string) =>
    request<SubstituteHoliday[]>(`/substitute-holidays${status ? `?status=${encodeURIComponent(status)}` : ''}`),
  mySubstituteHolidays: () => request<SubstituteHoliday[]>('/leave/my/substitute-holidays'),
  scheduleSubstitute: (s: SubstituteHoliday, scheduledDate: string) =>
    request<SubstituteHoliday>(`/substitute-holidays/${s.id}/schedule`, { method: 'POST', ...json({ scheduledDate, version: s.version }) }),

  // Notifications
  notifications: (limit = 50) => request<NotificationList>(`/notifications?limit=${limit}`),
  markNotificationRead: (id: string) => request<NotificationItem>(`/notifications/${id}/read`, { method: 'POST' }),

  // Employee self-service payslips
  /** `poll`: a periodic status check, not something the person did, so it does not count as session activity. */
  myPayslips: (poll = false) => request<OwnPayslipList>('/me/payslips', poll ? background() : {}),
  myPayslip: (runId: string) => request<OwnPayslip>(`/me/payslips/${runId}`),
  myPayslipExplanation: (runId: string, poll = false) =>
    request<PayslipExplanation>(`/me/payslips/${runId}/explanation`, poll ? background() : {}),
  /** Queues the explanation (idempotent). 202 while queued; 200 with the saved result or the UNAVAILABLE state. The provider is called later, by the server's worker. */
  requestPayslipExplanation: (runId: string) =>
    request<PayslipExplanation>(`/me/payslips/${runId}/explanation`, { method: 'POST' }),
  myPayslipChange: (runId: string, comparisonRunId: string) => request<PayslipChange>(`/me/payslips/${runId}/compare/${comparisonRunId}`),
  /** Never cached by the browser; the token travels only in the Authorization header. */
  myPayslipPdf: (runId: string) => requestBlob(`/me/payslips/${runId}/document`, { cache: 'no-store' }, 'application/pdf'),

  // Management employee breakdown and company payroll settings (Admin and Payroll Officer read; the Admin writes)
  payrollBreakdown: (month: string, employeeId: string) => request<PayrollEmployeeBreakdown>(`/payroll/runs/${month}/employees/${employeeId}`),
  payrollSettings: () => request<PayrollSettings>('/payroll/settings'),
  savePayrollSettings: (employerName: string, workJurisdiction: CompanyJurisdiction, version: number | null) =>
    request<PayrollSettings>('/payroll/settings', { method: 'PUT', ...json({ employerName, workJurisdiction, version }) }),
  forfeiturePolicy: () => request<ForfeiturePolicy>('/payroll/forfeiture-policy'),
  declareForfeiturePolicy: (applies: boolean) =>
    request<ForfeiturePolicy>('/payroll/forfeiture-policy', { method: 'POST', ...json({ applies }) }),
  glossaryStatus: () => request<GlossaryStatus>('/payroll/glossary-status'),

  // Payroll Calculator: a simulation; neither call writes anything.
  calculatorDefaults: (month: string, signal?: AbortSignal) =>
    request<CalculatorDefaults>(`/calculator/defaults?month=${encodeURIComponent(month)}`, { signal }),
  calculatorCompare: (baseline: CalculatorScenario, scenario: CalculatorScenario, signal?: AbortSignal) =>
    request<CalculatorComparison>('/calculator/compare', { method: 'POST', ...json({ baseline, scenario }), signal }),

  // AI Payroll Review (Admin and Payroll Officer): read-only.
  reviewOptions: (month: string, signal?: AbortSignal) => request<ReviewOptions>(`/payroll/runs/${month}/review`, { signal }),
  askReview: (month: string, body: ReviewRequest, signal?: AbortSignal) =>
    request<ReviewAnswer>(`/payroll/runs/${month}/review`, { method: 'POST', ...json(body), signal }),
};
