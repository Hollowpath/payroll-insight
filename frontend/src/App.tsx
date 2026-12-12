import { useEffect, useRef, useState, type ReactNode } from 'react';
import { Link, NavLink, Navigate, Outlet, Route, Routes, useLocation } from 'react-router-dom';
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
import { ThemeToggle } from './ThemeToggle';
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
import type { Role, SystemInfo } from './types';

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
        <NavLink key={item.to} to={item.to} end className="inline-flex items-center gap-2 border-b-[3px] border-transparent pt-3 pb-2 text-[0.95rem] text-ink no-underline hover:border-rule hover:text-ink aria-[current=page]:border-accent aria-[current=page]:text-accent max-[56rem]:border-b max-[56rem]:border-rule-soft max-[56rem]:py-2.5 max-[56rem]:aria-[current=page]:border-accent">
          {item.label}
          {item.to === '/approvals' && count != null && count > 0 && (
            <span className="badge ml-2 border-accent bg-accent font-bold text-on-accent" aria-label={`${count} pending`}> {count}</span>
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
  const [info, setInfo] = useState<SystemInfo | null>(null);
  useEffect(() => {
    let live = true;
    const load = () =>
      api.systemInfo().then(
        (next) => {
          if (live) setInfo(next);
        },
        () => {},
      );
    load();
    // During a rehearsal the business time keeps moving, so the banner is refreshed; an ordinary demo date only changes at midnight.
    const timer = window.setInterval(load, 60_000);
    return () => {
      live = false;
      window.clearInterval(timer);
    };
  }, []);
  if (info?.rehearsalActive && info.businessNow) {
    return (
      <p role="status" className="state state-error" style={{ margin: 0, textAlign: 'center' }}>
        Rehearsal clock (synthetic data only): business time is {companyTime(info.businessNow)}
        {info.realNow ? `, real time ${companyTime(info.realNow)}` : ''}
        {info.rehearsalExpiresAt ? `. This rehearsal ends at ${companyTime(info.rehearsalExpiresAt)} (real time); after that, business actions are refused.` : '.'}
      </p>
    );
  }
  const date = info?.demoTimeActive && info.businessDate ? info.businessDate : null;
  if (!date) return null;
  return (
    <p role="status" className="state state-error" style={{ margin: 0, textAlign: 'center' }}>
      Demo business date: {date} (local demonstration clock, not today&apos;s real date)
    </p>
  );
}

/** An instant as company time (Asia/Kuala_Lumpur), to the minute, for the rehearsal banner. */
function companyTime(iso: string): string {
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return iso;
  return `${d.toLocaleString('en-GB', { timeZone: 'Asia/Kuala_Lumpur', dateStyle: 'medium', timeStyle: 'short' })} (Kuala Lumpur)`;
}

function home(role: Role): string {
  return role === 'EMPLOYEE' ? '/profile' : '/employees';
}

function Shell() {
  const { status, user, logout, logoutError, loggingOut } = useAuth();
  // Narrow screens show the navigation behind a Menu disclosure; it closes after any navigation and on Escape.
  const [menuOpen, setMenuOpen] = useState(false);
  const menuButton = useRef<HTMLButtonElement>(null);
  const { pathname } = useLocation();
  useEffect(() => setMenuOpen(false), [pathname]);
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
      <header className="relative z-20 grid grid-cols-[minmax(0,1fr)_auto] items-center gap-x-4 border-b-2 border-ink bg-paper px-[max(var(--gutter),calc((100%-var(--page-max))/2))] max-[56rem]:pt-1" onKeyDown={(e) => {
        if (e.key === 'Escape' && menuOpen) {
          setMenuOpen(false);
          menuButton.current?.focus();
        }
      }}>
        <Link to="/" className="col-start-1 row-start-1 mt-3.5 mb-2.5 text-lg font-bold tracking-tight text-ink no-underline hover:text-ink">
          HR &amp; Payroll <span className="ml-2 text-xs font-medium tracking-wider text-ink2 uppercase">(local demo)</span>
        </Link>
        <button type="button" ref={menuButton} className="col-start-2 row-start-1 hidden min-h-10 cursor-pointer items-center rounded-xs border-2 border-ink bg-transparent px-4 font-semibold text-ink aria-expanded:bg-wash max-[56rem]:inline-flex" aria-expanded={menuOpen} aria-controls="main-nav" onClick={() => setMenuOpen((o) => !o)}>
          Menu
        </button>
        <nav id="main-nav" aria-label="Main" className={`col-span-2 row-start-2 flex flex-wrap gap-x-7 border-t border-rule-soft max-[56rem]:row-start-3 max-[56rem]:flex-col max-[56rem]:gap-0 ${menuOpen ? '' : 'max-[56rem]:hidden'}`} onClick={(e) => {
          // Activating any link closes the narrow-screen menu, including the link for the page already open (no route change then).
          // The links disappear with the menu, so focus moves to the Menu button, which stays visible.
          if (menuOpen && (e.target as Element).closest('a')) {
            setMenuOpen(false);
            menuButton.current?.focus();
          }
        }}>
          <NavItems role={user.role} />
        </nav>
        <div className="col-start-2 row-start-1 flex flex-wrap items-center justify-end gap-x-3 gap-y-2 py-1.5 text-sm text-ink2 max-[56rem]:col-span-2 max-[56rem]:col-start-1 max-[56rem]:row-start-2 max-[56rem]:justify-start max-[56rem]:pt-0 max-[56rem]:pb-2.5">
          <ThemeToggle />
          <NotificationBell />
          <span className="order-first max-[56rem]:basis-full">
            {user.displayName} · {roleLabel[user.role]}
          </span>
          <button type="button" className="button min-h-9 px-3.5 py-0.5 text-[0.9rem]" onClick={logout} disabled={loggingOut}>
            Sign out
          </button>
        </div>
      </header>
      {logoutError && (
        <p role="alert" className="state state-error" style={{ margin: 0, textAlign: 'center' }}>
          {logoutError}
        </p>
      )}
      <main className="mx-auto w-full max-w-[calc(var(--page-max)+2*var(--gutter))] px-(--gutter) pt-10 pb-6 max-[56rem]:pt-6 max-[56rem]:pb-4">
        <Outlet />
      </main>
      <footer className="mx-auto mt-10 w-full max-w-[calc(var(--page-max)+2*var(--gutter))] border-t border-rule px-(--gutter) pt-4 pb-6 text-xs text-ink2" role="contentinfo" aria-label="Limitations">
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
