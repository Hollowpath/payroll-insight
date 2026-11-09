import type { ReactNode } from 'react';
import { Link, NavLink, Navigate, Outlet, Route, Routes } from 'react-router-dom';
import { useAuth } from './auth';
import { roleLabel } from './components';
import { EmployeeDetailPage } from './pages/EmployeeDetailPage';
import { EmployeeCreatePage, EmployeeEditPage } from './pages/EmployeeFormPage';
import { EmployeeListPage } from './pages/EmployeeListPage';
import { LoginPage } from './pages/LoginPage';
import { ProfilePage } from './pages/ProfilePage';
import { AllocationsPage } from './pages/AllocationsPage';
import { ApprovalsPage } from './pages/ApprovalsPage';
import { CompanyCalendarPage } from './pages/CompanyCalendarPage';
import { LeavePage } from './pages/LeavePage';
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
        { to: '/allocations', label: 'Leave entitlements' },
        { to: '/calendar', label: 'Holidays' },
      ];
    case 'PAYROLL_OFFICER':
      return [
        { to: '/employees', label: 'Employees' },
        { to: '/approvals', label: 'Approvals' },
        { to: '/leave', label: 'My leave' },
        { to: '/profile', label: 'My profile' },
      ];
    case 'EMPLOYEE':
      return [
        { to: '/leave', label: 'My leave' },
        { to: '/profile', label: 'My profile' },
      ];
  }
}

function NavItems({ role }: { role: Role }) {
  const { count } = useApprovalsCount();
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

function home(role: Role): string {
  return role === 'EMPLOYEE' ? '/profile' : '/employees';
}

function Shell() {
  const { user, logout } = useAuth();
  // No page is remembered across sign-out or sign-in: a signed-out session leaves nothing behind, and every new
  // sign-in starts at the role's own home page (see Landing). The server enforces access regardless.
  if (!user) return <Navigate to="/login" replace />;
  return (
    <ApprovalsCountProvider>
      <header className="topbar">
        <Link to="/" className="brand">
          HR &amp; Payroll <span className="muted">(local demo)</span>
        </Link>
        <nav aria-label="Main">
          <NavItems role={user.role} />
        </nav>
        <div className="who">
          <span>
            {user.displayName} · {roleLabel[user.role]}
          </span>
          <button type="button" className="button" onClick={logout}>
            Sign out
          </button>
        </div>
      </header>
      <main className="content">
        <Outlet />
      </main>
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
      <Route element={<Shell />}>
        <Route index element={<Landing />} />
        <Route path="/employees" element={<OnlyFor roles={['ADMIN', 'PAYROLL_OFFICER']}><EmployeeListPage /></OnlyFor>} />
        <Route path="/employees/new" element={<OnlyFor roles={['ADMIN']}><EmployeeCreatePage /></OnlyFor>} />
        <Route path="/employees/:id" element={<OnlyFor roles={['ADMIN', 'PAYROLL_OFFICER']}><EmployeeDetailPage /></OnlyFor>} />
        <Route path="/employees/:id/edit" element={<OnlyFor roles={['ADMIN']}><EmployeeEditPage /></OnlyFor>} />
        <Route path="/profile" element={<OnlyFor roles={['EMPLOYEE', 'PAYROLL_OFFICER']}><ProfilePage /></OnlyFor>} />
        <Route path="/leave" element={<OnlyFor roles={['EMPLOYEE', 'PAYROLL_OFFICER']}><LeavePage /></OnlyFor>} />
        <Route path="/approvals" element={<OnlyFor roles={['ADMIN', 'PAYROLL_OFFICER']}><ApprovalsPage /></OnlyFor>} />
        <Route path="/calendar" element={<OnlyFor roles={['ADMIN']}><CompanyCalendarPage /></OnlyFor>} />
        <Route path="/allocations" element={<OnlyFor roles={['ADMIN']}><AllocationsPage /></OnlyFor>} />
        <Route path="*" element={<p className="state state-empty">Page not found.</p>} />
      </Route>
    </Routes>
  );
}
