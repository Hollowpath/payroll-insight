import { useEffect, useState, type ReactNode } from 'react';
import { Link, NavLink, Navigate, Outlet, Route, Routes } from 'react-router-dom';
import { api } from './api';
import { useAuth } from './auth';
import { roleLabel } from './components';
import { EmployeeDetailPage } from './pages/EmployeeDetailPage';
import { EmployeeCreatePage, EmployeeEditPage } from './pages/EmployeeFormPage';
import { EmployeeListPage } from './pages/EmployeeListPage';
import { LoginPage } from './pages/LoginPage';
import { AuthLoading, AuthUnavailable, SignInRefused } from './pages/SignInScreens';
import { ProfilePage } from './pages/ProfilePage';
import { AllocationsPage } from './pages/AllocationsPage';
import { ApprovalsPage } from './pages/ApprovalsPage';
import { CompanyCalendarPage } from './pages/CompanyCalendarPage';
import { LeavePage } from './pages/LeavePage';
import { OvertimePage } from './pages/OvertimePage';
import { NotificationBell } from './NotificationBell';
import { CompanyPayrollPage } from './pages/CompanyPayrollPage';
import { PayrollEmployeePage } from './pages/PayrollEmployeePage';
import { PayrollPage } from './pages/PayrollPage';
import { PayslipChangePage } from './pages/PayslipChangePage';
import { PayslipExplanationPage } from './pages/PayslipExplanationPage';
import { PayslipsPage } from './pages/PayslipsPage';
import { PayrollChangePage } from './pages/PayrollChangePage';
import { PayrollRunPage } from './pages/PayrollRunPage';
import { SubstituteDaysPage } from './pages/SubstituteDaysPage';
import { ApprovalsCountProvider, useApprovalsCount } from './approvalsCount';
import type { Role } from './types';

/** Navigation lists only screens that exist and work for the role. */
function navFor(role: Role): { to: string; label: string }[] {
  switch (role) {
    case 'ADMIN':
      return [
        { to: '/employees', label: 'Employees' },
        { to: '/employees/new', label: 'Add employee' },
        { to: '/approvals', label: 'Approvals' },
        { to: '/payroll', label: 'Payroll' },
        { to: '/company/payroll', label: 'Company payroll' },
        { to: '/substitute-days', label: 'Substitute days' },
        { to: '/allocations', label: 'Leave entitlements' },
        { to: '/calendar', label: 'Holidays' },
      ];
    case 'PAYROLL_OFFICER':
      return [
        { to: '/employees', label: 'Employees' },
        { to: '/approvals', label: 'Approvals' },
        { to: '/payroll', label: 'Payroll' },
        { to: '/leave', label: 'My leave' },
        { to: '/substitute-days', label: 'Substitute days' },
        { to: '/overtime', label: 'Overtime' },
        { to: '/payslips', label: 'Payslips' },
        { to: '/profile', label: 'My profile' },
      ];
    case 'EMPLOYEE':
      return [
        { to: '/leave', label: 'My leave' },
        { to: '/substitute-days', label: 'Substitute days' },
        { to: '/overtime', label: 'Overtime' },
        { to: '/payslips', label: 'Payslips' },
        { to: '/profile', label: 'My profile' },
      ];
  }
}

function NavItems({ role }: { role: Role }) {
  const { total: count } = useApprovalsCount();
  return (
    <>
      {navFor(role).map((item) => (
        <NavLink key={item.to} to={item.to} end>
          {item.label}
          {item.to === '/approvals' && count != null && count > 0 && (
            <span className="badge" aria-label={`${count} pending`}> {count}</span>
          )}
        </NavLink>
      ))}
    </>
  );
}

/**
 * Shown on every page only while a local demonstration offset moves the business date away from real time, so no screen
 * can be mistaken for the real date. A failure to read it is ignored: nothing else depends on it.
 */
function DemoTimeBanner() {
  const [date, setDate] = useState<string | null>(null);
  useEffect(() => {
    let live = true;
    api.systemInfo().then(
      (info) => {
        if (live) setDate(info.demoTimeActive && info.businessDate ? info.businessDate : null);
      },
      () => {},
    );
    return () => {
      live = false;
    };
  }, []);
  if (!date) return null;
  return (
    <p role="status" className="state state-error" style={{ margin: 0, textAlign: 'center' }}>
      Demo business date: {date} (local demonstration clock, not today&apos;s real date)
    </p>
  );
}

function home(role: Role): string {
  return role === 'EMPLOYEE' ? '/profile' : '/employees';
}

function Shell() {
  const { status, user, logout, logoutError, loggingOut } = useAuth();
  // Wait for the backend's answer before deciding anything: a protected URL opened directly must not flash a redirect, and a failed
  // discovery shows a retry rather than a sign-in form.
  if (status === 'loading') return <AuthLoading />;
  if (status === 'error') return <AuthUnavailable />;
  // No page is remembered across sign-out or sign-in: a signed-out session leaves nothing behind, and every new
  // sign-in starts at the role's own home page (see Landing). The server enforces access regardless.
  if (!user) return <Navigate to="/login" replace />;
  return (
    <ApprovalsCountProvider>
      <DemoTimeBanner />
      <header className="topbar">
        <Link to="/" className="brand">
          HR &amp; Payroll <span className="muted">(local demo)</span>
        </Link>
        <nav aria-label="Main">
          <NavItems role={user.role} />
        </nav>
        <div className="who">
          <NotificationBell />
          <span>
            {user.displayName} · {roleLabel[user.role]}
          </span>
          <button type="button" className="button" onClick={logout} disabled={loggingOut}>
            Sign out
          </button>
        </div>
      </header>
      {logoutError && (
        <p role="alert" className="state state-error" style={{ margin: 0, textAlign: 'center' }}>
          {logoutError}
        </p>
      )}
      <main className="content">
        <Outlet />
      </main>
      <footer className="content muted" role="contentinfo" aria-label="Limitations">
        <small>
          Local demonstration with synthetic data. A payslip is released only after the external payment is recorded (this does not meet
          Regulation 9 timing, D-73). This application does not make payments or produce bank files and is not a statutory-compliance guarantee.
        </small>
      </footer>
    </ApprovalsCountProvider>
  );
}

/** Screens a role may not use render a neutral message; the server enforces the real restriction. */
function OnlyFor({ roles, children }: { roles: Role[]; children: ReactNode }) {
  const { user } = useAuth();
  if (!user || !roles.includes(user.role)) {
    return <p role="alert" className="state state-error">This page is not available for your role.</p>;
  }
  return <>{children}</>;
}

function Landing() {
  const { user } = useAuth();
  return <Navigate to={user ? home(user.role) : '/login'} replace />;
}

export function App() {
  return (
    <Routes>
      <Route path="/login" element={<LoginPage />} />
      <Route path="/signin/not-authorized" element={<SignInRefused kind="not-authorized" />} />
      <Route path="/signin/error" element={<SignInRefused kind="error" />} />
      <Route element={<Shell />}>
        <Route index element={<Landing />} />
        <Route path="/employees" element={<OnlyFor roles={['ADMIN', 'PAYROLL_OFFICER']}><EmployeeListPage /></OnlyFor>} />
        <Route path="/employees/new" element={<OnlyFor roles={['ADMIN']}><EmployeeCreatePage /></OnlyFor>} />
        <Route path="/employees/:id" element={<OnlyFor roles={['ADMIN', 'PAYROLL_OFFICER']}><EmployeeDetailPage /></OnlyFor>} />
        <Route path="/employees/:id/edit" element={<OnlyFor roles={['ADMIN']}><EmployeeEditPage /></OnlyFor>} />
        <Route path="/profile" element={<OnlyFor roles={['EMPLOYEE', 'PAYROLL_OFFICER']}><ProfilePage /></OnlyFor>} />
        <Route path="/leave" element={<OnlyFor roles={['EMPLOYEE', 'PAYROLL_OFFICER']}><LeavePage /></OnlyFor>} />
        <Route path="/overtime" element={<OnlyFor roles={['EMPLOYEE', 'PAYROLL_OFFICER']}><OvertimePage /></OnlyFor>} />
        <Route path="/approvals" element={<OnlyFor roles={['ADMIN', 'PAYROLL_OFFICER']}><ApprovalsPage /></OnlyFor>} />
        <Route path="/payroll" element={<OnlyFor roles={['ADMIN', 'PAYROLL_OFFICER']}><PayrollPage /></OnlyFor>} />
        <Route path="/payroll/:month/employees/:id" element={<OnlyFor roles={['ADMIN', 'PAYROLL_OFFICER']}><PayrollEmployeePage /></OnlyFor>} />
        <Route path="/company/payroll" element={<OnlyFor roles={['ADMIN']}><CompanyPayrollPage /></OnlyFor>} />
        <Route path="/payroll/:month/changes/:comparisonMonth" element={<OnlyFor roles={['ADMIN', 'PAYROLL_OFFICER']}><PayrollChangePage /></OnlyFor>} />
        <Route path="/payroll/:month" element={<OnlyFor roles={['ADMIN', 'PAYROLL_OFFICER']}><PayrollRunPage /></OnlyFor>} />
        <Route path="/payslips" element={<OnlyFor roles={['EMPLOYEE', 'PAYROLL_OFFICER']}><PayslipsPage /></OnlyFor>} />
        <Route path="/payslips/:runId/explanation" element={<OnlyFor roles={['EMPLOYEE', 'PAYROLL_OFFICER']}><PayslipExplanationPage /></OnlyFor>} />
        <Route path="/payslips/:runId/compare/:comparisonRunId" element={<OnlyFor roles={['EMPLOYEE', 'PAYROLL_OFFICER']}><PayslipChangePage /></OnlyFor>} />
        <Route path="/substitute-days" element={<SubstituteDaysPage />} />
        <Route path="/calendar" element={<OnlyFor roles={['ADMIN']}><CompanyCalendarPage /></OnlyFor>} />
        <Route path="/allocations" element={<OnlyFor roles={['ADMIN']}><AllocationsPage /></OnlyFor>} />
        <Route path="*" element={<p className="state state-empty">Page not found.</p>} />
      </Route>
    </Routes>
  );
}
