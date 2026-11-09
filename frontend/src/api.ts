import type {
  AllocationHistoryEntry,
  AllocationRow,
  ApprovalsView,
  Balance,
  Holiday,
  LeavePreview,
  LeaveRequestView,
  LeaveType,
  AdminEmployeeView,
  AuditEntry,
  CreatedEmployee,
  EmployeeSummary,
  LoginResponse,
  Me,
  OfficerEmployeeView,
  PageView,
  SelfProfileView,
} from './types';

/** A failed API call in the backend's single problem shape. */
export class ApiError extends Error {
  readonly status: number;
  readonly title: string;
  readonly fieldErrors: Record<string, string>;

  constructor(status: number, title: string, detail: string, fieldErrors: Record<string, string> = {}) {
    super(detail || title);
    this.status = status;
    this.title = title;
    this.fieldErrors = fieldErrors;
  }
}

// The bearer token lives only in memory: it is not written to local/session storage and is lost on reload.
let accessToken: string | null = null;
let onUnauthorized: (() => void) | null = null;

export function setAccessToken(token: string | null): void {
  accessToken = token;
}

export function setUnauthorizedHandler(handler: (() => void) | null): void {
  onUnauthorized = handler;
}

async function request<T>(path: string, init: RequestInit = {}): Promise<T> {
  const headers = new Headers(init.headers);
  headers.set('Accept', 'application/json');
  if (init.body) headers.set('Content-Type', 'application/json');
  if (accessToken) headers.set('Authorization', `Bearer ${accessToken}`);

  let response: Response;
  try {
    response = await fetch(`/api${path}`, { ...init, headers });
  } catch {
    throw new ApiError(0, 'Network error', 'The server could not be reached. Is the backend running?');
  }

  if (response.status === 401 && accessToken) {
    onUnauthorized?.();
  }
  if (!response.ok) {
    let body: { title?: string; detail?: string; errors?: Record<string, string> } = {};
    try {
      body = await response.json();
    } catch {
      /* non-JSON error body */
    }
    throw new ApiError(response.status, body.title ?? 'Request failed', body.detail ?? 'The request failed.', body.errors);
  }
  if (response.status === 204) return undefined as T;
  return (await response.json()) as T;
}

const json = (value: unknown): RequestInit => ({ body: JSON.stringify(value) });

export const api = {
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

  // Phase 2
  holidays: (year: number) => request<Holiday[]>(`/leave/holidays?year=${year}`),
  addHoliday: (date: string, name: string) =>
    request<Holiday>('/leave/holidays', { method: 'POST', ...json({ date, name }) }),
  changeHoliday: (h: Holiday, date: string, name: string) =>
    request<Holiday>(`/leave/holidays/${h.id}`, { method: 'PUT', ...json({ date, name, version: h.version }) }),
  removeHoliday: (h: Holiday) =>
    request<void>(`/leave/holidays/${h.id}?version=${h.version}`, { method: 'DELETE' }),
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
};
