import { Suspense, lazy, useCallback, useEffect, useRef, useState, type ReactNode } from 'react';
import { Bars3Icon, XMarkIcon } from '@heroicons/react/24/outline';
import { Link, NavLink, Navigate, Outlet, Route, Routes, useLocation } from 'react-router-dom';
import { api } from './api';
import { useAuth } from './auth';
import { SessionWarningBanner } from './SessionWarning';
import { Loading, roleLabel } from './components';
import { EmployeeDetailPage } from './pages/EmployeeDetailPage';
import { EmployeeCreatePage, EmployeeEditPage } from './pages/EmployeeFormPage';
import { EmployeeListPage } from './pages/EmployeeListPage';
import { LoginPage } from './pages/LoginPage';
import { AccountChanged, AuthLoading, AuthUnavailable, BrowserUnsupported, SignInRefused, SignOutUnconfirmed } from './pages/SignInScreens';
import { ProfilePage } from './pages/ProfilePage';
import { AccountEmailPage } from './pages/EmailChange';
import { AllocationsPage } from './pages/AllocationsPage';
import { ApprovalsPage } from './pages/ApprovalsPage';
import { CompanyCalendarPage } from './pages/CompanyCalendarPage';
import { LeavePage } from './pages/LeavePage';
import { OvertimePage } from './pages/OvertimePage';
import { AccountMenu } from './AccountMenu';
import { NotificationBell } from './NotificationBell';
import { ThemeToggle } from './ThemeToggle';
import { Wordmark } from './Brand';
import { announceOverlay, useCloseOnOtherOverlay, useMediaQuery } from './overlay';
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

// Loaded when first opened, which keeps the main bundle under the build's size warning.
const CalculatorPage = lazy(() => import('./pages/CalculatorPage').then((m) => ({ default: m.CalculatorPage })));
const PayrollReviewPage = lazy(() => import('./pages/PayrollReviewPage').then((m) => ({ default: m.PayrollReviewPage })));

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
        { to: '/calculator', label: 'Calculator' },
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
        { to: '/calculator', label: 'Calculator' },
      ];
    case 'EMPLOYEE':
      return [
        { to: '/leave', label: 'My leave' },
        { to: '/substitute-days', label: 'Substitute days' },
        { to: '/overtime', label: 'Overtime' },
        { to: '/payslips', label: 'Payslips' },
        { to: '/calculator', label: 'Calculator' },
      ];
  }
}

function NavItems({ role }: { role: Role }) {
  const { total: count } = useApprovalsCount();
  return (
    <>
      {navFor(role).map((item) => (
        <NavLink key={item.to} to={item.to} end className="nav-link">
          {item.label}
          {item.to === '/approvals' && count != null && count > 0 && (
            <span className="nav-count" aria-label={`${count} pending`}> {count}</span>
          )}
        </NavLink>
      ))}
    </>
  );
}

/**
 * Local mode only: shown on every page while a local demonstration offset moves the business date away from real time, so no
 * screen can be mistaken for the real date. A failure to read it is ignored: nothing else depends on it.
 */
function DemoTimeBanner() {
  const [info, setInfo] = useState<SystemInfo | null>(null);
  useEffect(() => {
    let live = true;
    api.systemInfo().then(
      (next) => {
        if (live) setInfo(next);
      },
      () => {},
    );
    return () => {
      live = false;
    };
  }, []);
  const date = info?.demoTimeActive && info.businessDate ? info.businessDate : null;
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
  // Narrow screens show the navigation behind a Menu disclosure; it closes after any navigation and on Escape.
  const [menuOpen, setMenuOpen] = useState(false);
  const menuButton = useRef<HTMLButtonElement>(null);
  const header = useRef<HTMLElement>(null);
  const { pathname } = useLocation();
  useEffect(() => setMenuOpen(false), [pathname]);
  // The navigation collapses behind the Menu button when its items would not fit: the Administrator has nine, the Payroll Officer eight, the Employee five.
  const role = user?.role;
  const compact = useMediaQuery(`(width < ${role === 'ADMIN' ? 72 : role === 'PAYROLL_OFFICER' ? 60 : 46}rem)`);
  // The narrow-screen sheet hangs below the header, so its height limit must allow for what the header holds (session warning, errors).
  const signedIn = Boolean(user);
  useEffect(() => {
    const el = header.current;
    if (!el || typeof ResizeObserver === 'undefined') return undefined;
    const observer = new ResizeObserver(() => el.style.setProperty('--header-height', `${el.offsetHeight}px`));
    observer.observe(el);
    return () => observer.disconnect();
  }, [signedIn]);
  const closeMenu = useCallback(() => setMenuOpen(false), []);
  useCloseOnOtherOverlay('menu', closeMenu);
  useEffect(() => {
    if (!menuOpen) return undefined;
    const outside = (e: MouseEvent) => {
      if (header.current && !header.current.contains(e.target as Node)) setMenuOpen(false);
    };
    document.addEventListener('mousedown', outside);
    return () => document.removeEventListener('mousedown', outside);
  }, [menuOpen]);
  // Wait for the backend's answer before deciding anything: a protected URL opened directly must not flash a redirect, and a failed
  // discovery shows a retry rather than a sign-in form.
  if (status === 'loading') return <AuthLoading />;
  if (status === 'error') return <AuthUnavailable />;
  // No page is remembered across sign-out or sign-in: a signed-out session leaves nothing behind, and every new
  // sign-in starts at the role's own home page (see Landing). The server enforces access regardless.
  if (!user) return <Navigate to="/login" replace />;
  return (
    <ApprovalsCountProvider>
      {status === 'local' && <DemoTimeBanner />}
      <header className="shell-header" data-compact={compact ? '' : undefined} data-open={compact && menuOpen ? '' : undefined} ref={header} onKeyDown={(e) => {
        if (e.key === 'Escape' && menuOpen) {
          setMenuOpen(false);
          menuButton.current?.focus();
        }
      }} onBlur={(e) => {
        // Keyboard focus leaving the open sheet closes it (a click outside is handled by the document listener below).
        if (compact && menuOpen && e.relatedTarget && !e.currentTarget.contains(e.relatedTarget as Node)) setMenuOpen(false);
      }}>
        <div className="shell-bar">
          <Link to="/" className="brand">
            <Wordmark tag={status === 'local' ? <span className="brand-tag">Local demo</span> : undefined} />
          </Link>
          <div className="shell-tools">
            <ThemeToggle />
            <NotificationBell />
          </div>
          <button type="button" ref={menuButton} className="menu-button" aria-expanded={menuOpen} aria-controls="main-nav" onClick={() => {
            const next = !menuOpen;
            setMenuOpen(next);
            if (next) announceOverlay('menu');
          }}>
            {menuOpen ? <XMarkIcon className="size-5" aria-hidden="true" /> : <Bars3Icon className="size-5" aria-hidden="true" />}
            Menu
          </button>
          <div className="shell-sheet">
            <nav id="main-nav" aria-label="Main" className="shell-nav" onClick={(e) => {
              // Activating any link closes the narrow-screen menu, including the link for the page already open (no route change then).
              // The links disappear with the menu, so focus moves to the Menu button, which stays visible.
              if (menuOpen && (e.target as Element).closest('a')) {
                setMenuOpen(false);
                menuButton.current?.focus();
              }
            }}>
              <NavItems role={user.role} />
            </nav>
            <div className="shell-account">
              <AccountMenu name={user.displayName} roleName={roleLabel[user.role]} hasProfile={user.role !== 'ADMIN'} hasLoginEmail={status === 'hosted'} onSignOut={logout} signingOut={loggingOut} inline={compact} />
            </div>
          </div>
        </div>
        <SessionWarningBanner />
        {/* Inside the sticky header: in view on a scrolled page, and above the narrow-screen menu rather than under it. */}
        {logoutError && (
          <p role="alert" className="state state-error" style={{ margin: 0, textAlign: 'center' }}>
            {logoutError}
          </p>
        )}
      </header>
      <main className="mx-auto w-full max-w-[calc(var(--page-max)+2*var(--gutter))] px-(--gutter) pt-8 pb-6 max-[47.99rem]:pt-5 max-[47.99rem]:pb-4">
        <Outlet />
      </main>
      {status === 'local' && (
      <footer className="mx-auto mt-10 w-full max-w-[calc(var(--page-max)+2*var(--gutter))] border-t border-rule px-(--gutter) pt-4 pb-6 text-xs text-ink2" role="contentinfo" aria-label="Limitations">
        <small>
          Local demonstration with synthetic data. A payslip is released only after the external payment is recorded (this does not meet the
          Regulation 9 timing requirement). This application does not make payments or produce bank files and is not a statutory-compliance guarantee.
        </small>
      </footer>
      )}
    </ApprovalsCountProvider>
  );
}

/** Screens a role may not use render a neutral message; the server enforces the real restriction. */
function OnlyFor({ roles, children }: { roles: Role[]; children: ReactNode }) {
  const { user } = useAuth();
  if (!user || !roles.includes(user.role)) {
    return (
      <section role="alert" className="state state-error access-denied">
        <h1>Access denied</h1>
        <p>This page is not available for your role.</p>
        <p>Use the navigation to reach the pages that are open to you.</p>
        <Link to="/" className="button">Go to my home page</Link>
      </section>
    );
  }
  return <>{children}</>;
}

/** Pages that exist only against the hosted identity provider. */
function HostedOnly({ children }: { children: ReactNode }) {
  const { status } = useAuth();
  if (status !== 'hosted') return <section role="alert" className="state state-error access-denied"><h1>This page is not available here</h1><p>It is available only when signing in through the identity provider.</p><Link to="/" className="button">Go to my home page</Link></section>;
  return <>{children}</>;
}

function Landing() {
  const { user } = useAuth();
  return <Navigate to={user ? home(user.role) : '/login'} replace />;
}

export function App() {
  const { accountChanged, signOutProblem, unsupportedSession } = useAuth();
  // Ahead of every route: nothing belonging to the earlier account stays mounted, and no page while a sign-out is not confirmed.
  if (accountChanged) return <AccountChanged />;
  if (signOutProblem) return <SignOutUnconfirmed />;
  if (unsupportedSession) return <BrowserUnsupported />;
  return (
    <Suspense fallback={<Loading label="Loading the page…" />}>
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
        <Route path="/account/email" element={<HostedOnly><AccountEmailPage /></HostedOnly>} />
        <Route path="/profile" element={<OnlyFor roles={['EMPLOYEE', 'PAYROLL_OFFICER']}><ProfilePage /></OnlyFor>} />
        <Route path="/leave" element={<OnlyFor roles={['EMPLOYEE', 'PAYROLL_OFFICER']}><LeavePage /></OnlyFor>} />
        <Route path="/overtime" element={<OnlyFor roles={['EMPLOYEE', 'PAYROLL_OFFICER']}><OvertimePage /></OnlyFor>} />
        <Route path="/approvals" element={<OnlyFor roles={['ADMIN', 'PAYROLL_OFFICER']}><ApprovalsPage /></OnlyFor>} />
        <Route path="/payroll" element={<OnlyFor roles={['ADMIN', 'PAYROLL_OFFICER']}><PayrollPage /></OnlyFor>} />
        <Route path="/payroll/:month/employees/:id" element={<OnlyFor roles={['ADMIN', 'PAYROLL_OFFICER']}><PayrollEmployeePage /></OnlyFor>} />
        <Route path="/company/payroll" element={<OnlyFor roles={['ADMIN']}><CompanyPayrollPage /></OnlyFor>} />
        <Route path="/payroll/:month/changes/:comparisonMonth" element={<OnlyFor roles={['ADMIN', 'PAYROLL_OFFICER']}><PayrollChangePage /></OnlyFor>} />
        <Route path="/payroll/:month/review" element={<OnlyFor roles={['ADMIN', 'PAYROLL_OFFICER']}><PayrollReviewPage /></OnlyFor>} />
        <Route path="/payroll/:month" element={<OnlyFor roles={['ADMIN', 'PAYROLL_OFFICER']}><PayrollRunPage /></OnlyFor>} />
        <Route path="/payslips" element={<OnlyFor roles={['EMPLOYEE', 'PAYROLL_OFFICER']}><PayslipsPage /></OnlyFor>} />
        <Route path="/payslips/:runId/explanation" element={<OnlyFor roles={['EMPLOYEE', 'PAYROLL_OFFICER']}><PayslipExplanationPage /></OnlyFor>} />
        <Route path="/payslips/:runId/compare/:comparisonRunId" element={<OnlyFor roles={['EMPLOYEE', 'PAYROLL_OFFICER']}><PayslipChangePage /></OnlyFor>} />
        <Route path="/calculator" element={<CalculatorPage />} />
        <Route path="/substitute-days" element={<SubstituteDaysPage />} />
        <Route path="/calendar" element={<OnlyFor roles={['ADMIN']}><CompanyCalendarPage /></OnlyFor>} />
        <Route path="/allocations" element={<OnlyFor roles={['ADMIN']}><AllocationsPage /></OnlyFor>} />
        <Route path="*" element={<section className="state state-empty"><h1>Page not found</h1><p>The page you asked for does not exist or has moved.</p><Link to="/" className="button">Go to my home page</Link></section>} />
      </Route>
    </Routes>
    </Suspense>
  );
}
