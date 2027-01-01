export type Role = 'ADMIN' | 'PAYROLL_OFFICER' | 'EMPLOYEE';
export type TaxResidency = 'RESIDENT' | 'NOT_RESIDENT' | 'NOT_DECLARED';
export type MaritalStatus = 'SINGLE' | 'NOT_SINGLE' | 'NOT_DECLARED';
export type Dependants = 'NONE' | 'ONE_OR_MORE' | 'NOT_DECLARED';
export type PayrollSupport = 'SUPPORTED' | 'UNSUPPORTED' | 'INCOMPLETE';

/** When the signed-in session ends, from the server (its own clock included, so the browser's is not trusted). */
export interface SessionTiming {
  /** Last activity + the idle timeout: the session ends here unless there is activity first. */
  idleExpiresAt: string;
  /** Eight hours after sign-in; activity never moves it. */
  absoluteExpiresAt: string;
  serverTime: string;
  idleTimeoutSeconds: number;
}

export interface Me {
  userId: string;
  role: Role;
  displayName: string;
  employeeId: string | null;
  employeeNo: string | null;
  /** Hosted mode, from /auth/me only: the CSRF token for this session. */
  csrfToken?: string;
}

export interface LoginResponse {
  accessToken: string;
  tokenType: string;
  expiresInSeconds: number;
  user: Me;
}

export interface TaxDeclarations {
  taxResidency: TaxResidency;
  maritalStatus: MaritalStatus;
  dependants: Dependants;
}

export interface SupportAssessment {
  status: PayrollSupport;
  reasons: string[];
}

export interface SalaryVersion {
  id: string;
  effectiveFrom: string;
  monthlyBasicSalary: number;
  reason: string;
}

export interface AdminEmployeeView {
  projection: 'ADMIN';
  id: string;
  employeeNo: string;
  fullName: string;
  identityNumber: string;
  dateOfBirth: string;
  citizenship: string;
  loginEmail: string;
  phone: string | null;
  role: Role;
  joinDate: string;
  lastWorkingDay: string | null;
  declarations: TaxDeclarations;
  payrollSupport: SupportAssessment;
  salaryHistory: SalaryVersion[];
  version: number;
  createdAt: string;
  updatedAt: string;
}

export interface OfficerEmployeeView {
  projection: 'OFFICER';
  id: string;
  employeeNo: string;
  fullName: string;
  maskedIdentityNumber: string;
  role: Role;
  joinDate: string;
  lastWorkingDay: string | null;
  declarations: TaxDeclarations;
  payrollSupport: SupportAssessment;
  salaryHistory: SalaryVersion[];
}

export interface SelfProfileView {
  projection: 'SELF';
  id: string;
  employeeNo: string;
  fullName: string;
  maskedIdentityNumber: string;
  dateOfBirth: string;
  loginEmail: string;
  phone: string | null;
  role: Role;
  joinDate: string;
  lastWorkingDay: string | null;
  declarations: TaxDeclarations;
}

export interface EmployeeSummary {
  id: string;
  employeeNo: string;
  fullName: string;
  loginEmail?: string; // Admin projection only
  role: Role;
  joinDate: string;
  lastWorkingDay: string | null;
  payrollSupport: PayrollSupport;
}

export interface PageView<T> {
  items: T[];
  page: number;
  size: number;
  totalElements: number;
  totalPages: number;
}

export interface CreatedEmployee {
  employee: AdminEmployeeView;
  initialPassword: string | null;
}

export interface AuditEntry {
  id: string;
  occurredAt: string;
  actor: string;
  action: string;
  summary: Record<string, unknown>;
}

export interface EmployeeFormValues {
  fullName: string;
  identityNumber: string;
  dateOfBirth: string;
  loginEmail: string;
  phone: string;
  joinDate: string;
  lastWorkingDay: string;
  role: Exclude<Role, 'ADMIN'>;
  monthlyBasicSalary: string;
  /** Only when a join-date correction moves into a month before the first salary. */
  joinMonthSalary: string;
  taxResidency: TaxResidency;
  maritalStatus: MaritalStatus;
  dependants: Dependants;
}

// ---- Phase 2: calendar, allocations, leave, approvals ----
export type LeaveType = 'ANNUAL' | 'UNPAID';
export type LeaveStatus = 'PENDING' | 'APPROVED' | 'REJECTED' | 'CANCELLED';

export interface MonthCount {
  monthStart: string;
  countedDays: number;
}

export interface LeaveRequestView {
  id: string;
  employeeId: string;
  employeeNo: string;
  employeeName: string;
  requesterRole: Role;
  leaveType: LeaveType;
  startDate: string;
  endDate: string;
  countedDays: number;
  months: MonthCount[];
  reason: string | null;
  status: LeaveStatus;
  submittedAt: string;
  decidedByName: string | null;
  decidedAt: string | null;
  decisionReason: string | null;
  cancelledAt: string | null;
  version: number;
}

export interface Balance {
  year: number;
  allocated: boolean;
  entitlement: number;
  used: number;
  reserved: number;
  available: number;
  allocationVersion: number | null;
}

export interface LeavePreview {
  countedDays: number;
  months: MonthCount[];
  balance: Balance | null;
  availableAfter: number | null;
}

export interface ApprovalsView {
  items: LeaveRequestView[];
  pendingCount: number;
  /** Pending overtime entries the caller may decide; kept apart from the leave pendingCount. */
  overtimePendingCount?: number;
}

// ---- Overtime: hours and status only. The API carries no pay amount, rate or salary, and neither does the UI. ----
/** INVALIDATED is an administrative invalidation (the date became a company holiday), not a rejection. */
export type OvertimeStatus = 'PENDING' | 'APPROVED' | 'REJECTED' | 'INVALIDATED';

export interface OvertimeEntryView {
  id: string;
  workDate: string;
  minutes: number;
  reason: string;
  status: OvertimeStatus;
  submittedAt: string;
  decidedAt: string | null;
  decisionReason: string | null;
  invalidatedAt: string | null;
  invalidationReason: string | null;
}

export interface OvertimeApprovalView {
  id: string;
  employeeId: string;
  employeeNo: string;
  employeeName: string;
  requesterRole: Role;
  workDate: string;
  minutes: number;
  reason: string;
  status: OvertimeStatus;
  submittedAt: string;
  decidedByName: string | null;
  decidedAt: string | null;
  decisionReason: string | null;
  version: number;
  invalidatedAt: string | null;
  invalidatedByName: string | null;
  invalidationReason: string | null;
}

export interface OvertimeApprovalsView {
  items: OvertimeApprovalView[];
  pendingCount: number;
}

/** Draft/Complete status of a holiday-calendar year; a year with no stored row is DRAFT. */
export interface CalendarYearView {
  year: number;
  status: 'DRAFT' | 'COMPLETE';
  completedAt: string | null;
  completedByName: string | null;
  completionRulesVersion: number | null;
  jurisdiction: string | null;
  noticeDeclaredAt: string | null;
  /** Complete before the typed-calendar rules: overtime stays blocked until it is reopened and Completed again. */
  legacyComplete: boolean;
  unclassifiedCount: number;
  /** Plain reasons a Draft year cannot be marked Complete yet. */
  completionBlockers: string[];
}

export type HolidayType =
  | 'UNCLASSIFIED'
  | 'MANDATORY'
  | 'SELECTED_SIX'
  | 'ADDITIONAL_FEDERAL'
  | 'OPTIONAL_COMPANY_PAID'
  | 'STATUTORY_SUBSTITUTE';

export type MandatoryKind = 'NATIONAL_DAY' | 'AGONG_BIRTHDAY' | 'RULER_OR_FT_DAY' | 'WORKERS_DAY' | 'MALAYSIA_DAY';

export interface Holiday {
  id: string;
  date: string;
  name: string;
  version: number;
  type: HolidayType;
  mandatoryKind: MandatoryKind | null;
  /** Set on a system-derived statutory replacement day (read-only). */
  replacesHolidayId: string | null;
  replacementReason: 'SUNDAY_REST_DAY' | 'OVERLAP' | null;
}

/** Business-clock disclosure; the demo fields are present only when a local demonstration offset is active. */
export interface SystemInfo {
  timeZone: string;
  demoTimeActive: boolean;
  businessNow?: string | null;
  businessDate?: string | null;
  /** True only during an isolated synthetic hosted rehearsal; then the real time and the rehearsal's real-time end are present too. */
  rehearsalActive?: boolean;
  realNow?: string | null;
  rehearsalExpiresAt?: string | null;
}

export interface AllocationRow {
  employeeId: string;
  employeeNo: string;
  employeeName: string;
  role: Role;
  joinDate: string;
  lastWorkingDay: string | null;
  balance: Balance;
}

export interface AllocationHistoryEntry {
  id: string;
  year: number;
  previousDays: number | null;
  newDays: number;
  reason: string;
  changedByName: string | null;
  changedAt: string;
}

export type OccupationalClassification =
  | 'STANDARD_NON_MANUAL'
  | 'MANUAL_LABOUR'
  | 'VEHICLE_OPERATOR'
  | 'MANUAL_LABOUR_SUPERVISOR'
  | 'DOMESTIC_EMPLOYEE';

export interface ClassificationEntry {
  id: string;
  effectiveFrom: string;
  classification: OccupationalClassification;
  reason: string;
  createdAt: string;
}

/** status is NOT_DECLARED (null classification and date) when no declaration is in force today. */
export interface ClassificationView {
  employeeId: string;
  status: 'DECLARED' | 'NOT_DECLARED';
  classification: OccupationalClassification | null;
  effectiveFrom: string | null;
  history: ClassificationEntry[];
}

// ---- Payroll (Admin and Payroll Officer management views)

export type PayrollRunStatus = 'DRAFT' | 'SUBMITTED' | 'APPROVED' | 'PAID' | 'BLOCKED_UNSUPPORTED' | string;

export interface PayrollTotals {
  gross: number;
  totalDeductions: number;
  netPay: number;
  employerTotal: number;
}

export interface PayrollRunSummary {
  id: string;
  wageMonth: string;
  status: PayrollRunStatus;
  intendedPaymentDate: string | null;
  displayedRevisionNo: number | null;
  includedEmployees: number;
  blockedEmployees: number;
  totals: PayrollTotals | null;
  submittedAt: string | null;
  approvedAt: string | null;
  paidAt: string | null;
  actualPaymentDate: string | null;
  registerOverdue: boolean;
  hasActiveRegisterRecord: boolean;
  blockedReason: string | null;
  csvAvailable: boolean;
}

export interface PayrollRunList {
  runs: PayrollRunSummary[];
}

/** A BLOCKED employee has a reason code and no amount. */
export interface PayrollEmployeeLine {
  employeeId: string;
  employeeNo: string;
  fullName: string;
  status: 'INCLUDED' | 'BLOCKED' | string;
  blockedReasonCode: string | null;
  gross: number | null;
  totalDeductions: number | null;
  netPay: number | null;
  employerTotal: number | null;
}

export interface PayrollRunDetail {
  run: PayrollRunSummary;
  employees: PayrollEmployeeLine[];
}

/** "What changed in this month's company payroll?": selected month minus comparison month. Amounts are exact decimal strings; `change` is signed and null when unavailable. */
export interface PayrollAmountChange {
  previous: string | null;
  selected: string | null;
  change: string | null;
}

export interface PayrollChangeSide {
  wageMonth: string;
  status: string;
  revisionNo: number | null;
  paid: boolean;
  hasSavedRevision: boolean;
}

export interface PayrollEmployeeChange {
  employeeId: string;
  employeeNo: string;
  fullName: string;
  presence: 'BOTH' | 'ADDED' | 'REMOVED';
  outcome: 'COMPARED' | 'ADDED' | 'REMOVED' | 'BLOCKED';
  /** null when the employee is not in that run, else INCLUDED or BLOCKED. */
  comparisonStatus: string | null;
  selectedStatus: string | null;
  comparisonBlockedReason: string | null;
  selectedBlockedReason: string | null;
  gross: PayrollAmountChange;
  totalDeductions: PayrollAmountChange;
  netPay: PayrollAmountChange;
  changed: boolean;
}

export interface PayrollCompanyChange {
  selected: PayrollChangeSide;
  comparison: PayrollChangeSide;
  direction: string;
  source: string;
  sample: string;
  comparable: boolean;
  warnings: string[];
  missing: string[];
  explanation: string;
  gross: PayrollAmountChange | null;
  totalDeductions: PayrollAmountChange | null;
  netPay: PayrollAmountChange | null;
  employees: PayrollEmployeeChange[];
}

export interface PayrollCheck {
  code: string;
  ok: boolean;
  message: string;
  employees: string[];
}

export interface PayrollReadiness {
  month: string;
  ready: boolean;
  runStatus: PayrollRunStatus | null;
  submissionOpensAt: string | null;
  windowClosesAt: string | null;
  registerDeadline: string | null;
  checks: PayrollCheck[];
}

export interface PayrollRunAction {
  run: { id: string; wageMonth: string; status: PayrollRunStatus; intendedPaymentDate: string | null; currentRevisionNo: number | null; version: number };
  revisionNo: number | null;
  payloadChecksum: string | null;
}

export interface PayrollDeclaration {
  kind: string;
  role: string;
  revisionId: string;
  declaredAt: string;
}

export interface PayrollRevision {
  id: string;
  revisionNo: number;
  createdAt: string;
  sourceFingerprint: string;
  calculationVersion: number;
  canonicalSchemaVersion: number;
  payloadChecksum: string;
  supersededAt: string | null;
  current: boolean;
  includedEmployees: number;
  blockedEmployees: number;
  totals: PayrollTotals | null;
}

export interface PayrollRevisions {
  run: PayrollRunAction['run'];
  revisions: PayrollRevision[];
}

export interface PayrollFieldChange {
  field: string;
  a: string | null;
  b: string | null;
}

export interface PayrollEmployeeComparison {
  employeeId: string;
  employeeNo: string;
  change: 'SAME' | 'CHANGED' | 'ADDED' | 'REMOVED';
  changes: PayrollFieldChange[];
}

export interface PayrollComparison {
  a: PayrollRevision;
  b: PayrollRevision;
  sameSourceFingerprint: boolean;
  samePayloadChecksum: boolean;
  employees: PayrollEmployeeComparison[];
}

export interface SubstituteHoliday {
  id: string;
  employeeId: string;
  employeeNo: string;
  employeeName: string;
  leaveRequestId: string;
  leaveStartDate: string;
  leaveEndDate: string;
  originDate: string;
  originHolidayType: string;
  status: string;
  scheduledDate: string | null;
  scheduledAt: string | null;
  version: number;
  /** The one year the server accepts a substitute day in. Absent from older servers: then only the server checks it. */
  scheduleYear?: number;
}

export interface BindingResult {
  holiday: Holiday;
  leaveRecounted: number;
  entitlementsCreated: number;
  overtimeInvalidated: number;
  substitutesDisplaced: number;
}

export interface NotificationItem {
  id: string;
  eventType: string;
  subjectType: string;
  subjectId: string;
  linkPath: string;
  params: Record<string, string | number>;
  createdAt: string;
  readAt: string | null;
}

export interface NotificationList {
  unreadCount: number;
  notifications: NotificationItem[];
}

// ---- Employee self-service payslips (Paid months only)

export interface OwnPayslipSummary {
  runId: string;
  wageMonth: string;
  actualPaymentDate: string;
  gross: number;
  totalDeductions: number;
  netPay: number;
  /** PENDING until the PDF is issued, then READY; null if no document exists. */
  documentStatus: 'PENDING' | 'READY' | null;
}

/** The guided "Explain my pay" answer: fixed wording from the saved revision. Amounts are the saved decimal strings. */
export interface PayslipExplanation {
  runId: string;
  wageMonth: string;
  status: string;
  explanation: string;
  earnings: { code: string; label: string; amount: string }[];
  deductions: { code: string; label: string; amount: string }[];
  gross: string;
  totalDeductions: string;
  netPay: string;
  sample: string;
  /** Present only when a provider's choices were accepted: server-rendered sentences and the authorized evidence each cites. */
  statements?: ExplanationStatement[];
  /** The async job: UNAVAILABLE (worker or provider off: show the sample, no button), NOT_REQUESTED, QUEUED, SUCCEEDED or FALLBACK. Absent means UNAVAILABLE. */
  jobState?: 'UNAVAILABLE' | 'NOT_REQUESTED' | 'QUEUED' | 'SUCCEEDED' | 'FALLBACK';
  /**
   * Points the server wrote from the saved payroll result (how basic pay was reached, what overtime was paid for, the wages contributions were
   * calculated on, the previous month's differences). Never provider output; present with or without an AI model. A model only orders them.
   */
  insights?: ExplanationStatement[];
  /** Server-written sentences on what differs from the previous Paid month. Computed from saved figures; never provider output. */
  changes?: string[];
}

/** One accepted statement. `text` and every evidence `amount` and `link` are rendered by the server from the caller's saved payslip. */
export interface ExplanationStatement {
  type: string;
  text: string;
  evidence: ExplanationEvidence[];
}

/** What a cited value is. Absent (an older server) means money. A day count or a number of minutes is never shown as money. */
export type EvidenceUnit = 'MYR' | 'DAYS' | 'MINUTES' | 'COUNT';

export interface ExplanationEvidence {
  id: string;
  label: string;
  /** The saved value as the server rendered it: a decimal for money (signed for a difference), a whole number otherwise. */
  amount: string;
  link: string;
  unit?: EvidenceUnit;
}

/** "Why did my net pay change?": selected month minus comparison month. Every figure is a saved decimal string; `change` is signed. */
export interface PayslipChangeLine {
  kind: 'EARNING' | 'DEDUCTION' | 'TOTAL' | 'NET';
  code: string;
  label: string;
  /** The comparison month's saved value (null when that month has none). */
  previous: string | null;
  /** The selected month's saved value (null when that month has none). */
  selected: string | null;
  change: string;
  changed: boolean;
}

export interface PayslipChange {
  selected: { runId: string; wageMonth: string };
  comparison: { runId: string; wageMonth: string };
  direction: string;
  source: string;
  explanation: string;
  components: PayslipChangeLine[];
  totals: PayslipChangeLine[];
  net: PayslipChangeLine;
  sample: string;
}

export interface OwnPayslipList {
  payslips: OwnPayslipSummary[];
}

/** The employee-safe payslip: no rule identifiers and no calculation intermediates. Amounts are exact decimal strings. */
export interface OwnPayslip {
  runId: string;
  wageMonth: string;
  actualPaymentDate: string;
  employerName: string;
  employeeNo: string;
  fullName: string;
  identitySuffix: string;
  dayCounts: Record<string, number | string>;
  earnings: Record<string, number | string>;
  deductions: Record<string, string>;
  totalDeductions: string;
  netPay: string;
  employerContributionsInformational: Record<string, string>;
}

// ---- Management employee breakdown, company payroll settings, glossary status

export interface PayrollComponentLine {
  code: string;
  side: 'EMPLOYEE' | 'EMPLOYER' | string;
  amount: number;
  facts: Record<string, unknown>;
}

/**
 * One employee's stored breakdown. employeeNo, fullName and identitySuffix are the revision's snapshot values;
 * currentIdentityNumber is a separate current-profile field (Admin: full, Officer: masked).
 */
export interface PayrollEmployeeBreakdown {
  runId: string;
  wageMonth: string;
  runStatus: PayrollRunStatus;
  revisionNo: number;
  employeeId: string;
  employeeNo: string;
  fullName: string;
  identitySuffix: string;
  currentIdentityNumber: string | null;
  result: Record<string, unknown>;
  components: PayrollComponentLine[];
}

export type CompanyJurisdiction =
  | 'JOHOR' | 'KEDAH' | 'KELANTAN' | 'MELAKA' | 'NEGERI_SEMBILAN' | 'PAHANG' | 'PERAK' | 'PERLIS' | 'PULAU_PINANG'
  | 'SELANGOR' | 'TERENGGANU' | 'KUALA_LUMPUR' | 'PUTRAJAYA';

export interface PayrollSettings {
  status: 'NOT_CONFIGURED' | 'CONFIGURED' | string;
  employerName: string | null;
  workJurisdiction: CompanyJurisdiction | null;
  payrollYear: number;
  version: number | null;
  updatedAt: string | null;
}

export interface ForfeiturePolicy {
  policyYear: number;
  status: 'NOT_DECLARED' | 'DOES_NOT_APPLY' | 'APPLIES' | string;
  applies: boolean | null;
  declaredAt: string | null;
}

export interface GlossaryStatus {
  released: boolean;
  verified: boolean;
  versionId: string | null;
  reviewedAt: string | null;
}

/** The Admin's view of an Employee's sign-in access (hosted mode). No address, subject or provider text. */
export type AccessStatus = 'NOT_APPLICABLE' | 'NOT_INVITED' | 'PENDING' | 'ACTIVE' | 'SUSPENDED' | 'REVOKED';

export interface EmployeeAccess {
  status: AccessStatus;
  invitationsEnabled: boolean;
  canInvite: boolean;
  canRevoke: boolean;
  canCancel: boolean;
  invitationExpired: boolean;
  sending: boolean;
  interrupted: boolean;
  recipientChanged: boolean;
  needsReconciliation: boolean;
  lastSendFailed: boolean;
  failureMessage: string | null;
  sentAt: string | null;
  expiresAt: string | null;
  acceptedAt: string | null;
  attempts: number;
  /** Suspension is reversible and separate from revocation (which is permanent). */
  canSuspend?: boolean;
  canReinstate?: boolean;
  canResetPassword?: boolean;
  /** Whether the sign-in provider has been brought into line with the application's decision (the application already enforces it). */
  providerSync?: 'IN_SYNC' | 'PENDING' | 'FAILED' | null;
}

// Effective-dated payroll declarations per employee (append-only; "NOT_DECLARED" is a stated unknown, never a value).
export type TriState = 'YES' | 'NO' | 'NOT_DECLARED';
export interface JurisdictionEntry { id: string; effectiveFrom: string; jurisdiction: CompanyJurisdiction; reason: string; createdAt: string }
export interface JurisdictionView { employeeId: string; status: 'DECLARED' | 'NOT_DECLARED'; current: JurisdictionEntry | null; history: JurisdictionEntry[] }
export interface TaxProfileEntry {
  id: string; effectiveFrom: string; taxResidency: TaxResidency; category1: TriState; priorEmployerIncome: TriState; tp1OptionalClaims: TriState;
  zakat: TriState; disability: TriState; dependants: TriState; benefitsInKind: TriState; livingAccommodation: TriState;
  additionalRemuneration: TriState; specialTaxRegime: TriState; reason: string; createdAt: string;
}
export interface TaxProfileView { employeeId: string; status: 'DECLARED' | 'NOT_DECLARED'; current: TaxProfileEntry | null; history: TaxProfileEntry[] }
export type ContributionAct = 'ACT_4' | 'ACT_800';
export interface ContributionEntry { id: string; effectiveFrom: string; firstContributionDate: string | null; noPriorContribution: boolean; reason: string; createdAt: string }
export interface ContributionActView { act: ContributionAct; status: 'DECLARED' | 'NOT_DECLARED'; current: ContributionEntry | null; history: ContributionEntry[] }
export interface ContributionHistoryView { employeeId: string; acts: ContributionActView[] }


export type EmailChangeState = 'NONE' | 'REQUESTING' | 'AWAITING_CODE' | 'CONFIRMING' | 'COMMITTED' | 'CANCELLED' | 'EXPIRED' | 'FAILED';
export interface EmailChange {
  state: EmailChangeState;
  expiresAt: string | null;
  /** The new address with most of it hidden (first character and domain initial only). */
  maskedNewEmail: string | null;
  startedByAdmin: boolean;
  /** The provider has a different address than this application and no change is open: needs the owner. */
  diverged: boolean;
  failureMessage: string | null;
  canStart: boolean;
  canConfirm: boolean;
  canCancel: boolean;
}

// ---- Payroll Calculator (docs/payroll-calculator.md). Money is a decimal string; the browser never does money arithmetic.
export interface CalculatorScenario {
  month: string;
  dateOfBirth: string;
  joinDate: string;
  lastWorkingDay: string | null;
  salaries: { effectiveFrom: string; monthlyBasic: string }[];
  classifications: { effectiveFrom: string; classification: string }[];
  companyHolidays: string[];
  unclassifiedHolidayDates: string[];
  substituteDates: string[];
  leave: { kind: 'ANNUAL' | 'UNPAID'; start: string; end: string }[];
  overtime: { workDate: string; minutes: number }[];
  act4History: CalculatorHistory;
  act800History: CalculatorHistory;
  tax: { residency: string; marital: string; dependants: string; noOtherItems: boolean };
  yearToDate: { gross: string; epf: string; pcb: string };
}
export interface CalculatorHistory {
  type: 'UNKNOWN' | 'NO_PRIOR' | 'FIRST_ON';
  date: string | null;
}
export type CalculatorSource = 'PERSONAL' | 'COMPANY' | 'SYNTHETIC' | 'UNAVAILABLE';
export interface CalculatorDefaults {
  source: 'PERSONAL' | 'SYNTHETIC';
  scenario: CalculatorScenario;
  provenance: { field: string; label: string; source: CalculatorSource; note: string | null }[];
  notes: string[];
}
export interface CalculatorLine {
  key: string;
  label: string;
  amount: string;
}
export interface CalculatorResult {
  status: 'SUPPORTED' | 'UNSUPPORTED';
  reasons: { component: string; message: string }[];
  earnings: CalculatorLine[];
  gross: string | null;
  deductions: CalculatorLine[];
  totalDeductions: string | null;
  netPay: string | null;
  employer: CalculatorLine[];
  employerContributions: string | null;
  totalEmployerCost: string | null;
  basis: {
    calendarDaysInMonth: number | null;
    eligibleCalendarDays: number | null;
    scheduledWorkingDays: number | null;
    paidWorkingDays: number | null;
    annualLeaveDays: number | null;
    unpaidWorkingDays: number | null;
    overtimeMinutes: number | null;
    rules: { scheme: string; ruleId: string }[];
    assumptions: string[];
  };
}
export interface CalculatorDifference {
  key: string;
  label: string;
  group: 'EARNING' | 'DEDUCTION' | 'EMPLOYER' | 'TOTAL';
  baseline: string | null;
  scenario: string | null;
  change: string | null;
}
export interface CalculatorComparison {
  baseline: CalculatorResult;
  scenario: CalculatorResult;
  differences: CalculatorDifference[];
}

// ---- AI Payroll Review (docs/ai-payroll-review.md). The server resolves and authorizes every reference again on each request.
export type ReviewLanguage = 'en' | 'ms';
export type ReviewComparisonKind = 'PREVIOUS_PAID' | 'REVISION' | 'MONTH';
export interface ReviewSide {
  wageMonth: string;
  revisionNo: number;
  status: string;
}
export interface ReviewOptions {
  wageMonth: string;
  runStatus: string;
  displayedRevisionNo: number | null;
  revisionNos: number[];
  previousPaid: ReviewSide | null;
  suggestions: { en: string[]; ms: string[] };
}
export interface ReviewMemory {
  comparisonKind: ReviewComparisonKind | null; // null: the conversation has a revision but nothing to compare it with
  baseMonth: string | null;
  baseRevisionNo: number | null;
  selectedRevisionNo: number | null;
  focusEmployeeId: string | null;
  intent: string | null;
  topics: string[];
}
export interface ReviewRequest {
  question: string;
  language?: ReviewLanguage;
  revisionNo?: number | null;
  compare?: { kind: ReviewComparisonKind; month?: string | null; revisionNo?: number | null } | null;
  context?: ReviewMemory | null;
}
export interface ReviewEvidenceLink {
  label: string;
  href: string;
}
export interface ReviewFinding {
  id: string;
  title: string;
  detail: string;
  basis: 'PERSISTED' | 'DERIVED' | 'INFERRED' | 'UNAVAILABLE';
  evidence: ReviewEvidenceLink[];
}
export interface ReviewAnswer {
  status: 'ANSWERED' | 'NEEDS_CLARIFICATION' | 'UNAVAILABLE' | 'UNSUPPORTED_QUESTION';
  mode: 'AI_PLANNED' | 'OFFLINE' | 'FALLBACK';
  modeLabel: string;
  language: ReviewLanguage;
  comparison: { kind: ReviewComparisonKind; selected: ReviewSide; base: ReviewSide; label: string; notes: string[] } | null;
  focus: { employeeId: string; employeeNo: string; fullName: string } | null;
  headline: string;
  findings: ReviewFinding[];
  reconciliation: {
    title: string;
    rows: { key: string; label: string; base: string | null; selected: string | null; change: string | null }[];
    residual: string;
    reconciles: boolean;
  } | null;
  contributors: {
    employeeId: string;
    employeeNo: string;
    fullName: string;
    presence: 'BOTH' | 'ONLY_SELECTED' | 'ONLY_BASE';
    state: string;
    grossChange: string | null;
    deductionChange: string | null;
    netChange: string | null;
    href: string;
  }[];
  unavailable: string[];
  clarification: { question: string; choices: { label: string; question: string; context: ReviewMemory | null }[] } | null;
  followUps: { label: string; question: string }[];
  context: ReviewMemory | null;
}
