export type Role = 'ADMIN' | 'PAYROLL_OFFICER' | 'EMPLOYEE';
export type TaxResidency = 'RESIDENT' | 'NOT_RESIDENT' | 'NOT_DECLARED';
export type MaritalStatus = 'SINGLE' | 'NOT_SINGLE' | 'NOT_DECLARED';
export type Dependants = 'NONE' | 'ONE_OR_MORE' | 'NOT_DECLARED';
export type PayrollSupport = 'SUPPORTED' | 'UNSUPPORTED' | 'INCOMPLETE';

export interface Me {
  userId: string;
  role: Role;
  displayName: string;
  employeeId: string | null;
  employeeNo: string | null;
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
  initialPassword: string;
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
}

export interface Holiday {
  id: string;
  date: string;
  name: string;
  version: number;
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
