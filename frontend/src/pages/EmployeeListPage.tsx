import { useState, type FormEvent } from 'react';
import { Link } from 'react-router-dom';
import { api } from '../api';
import { useAuth } from '../auth';
import { Empty, ErrorState, Loading, SupportBadge, TableRegion, roleLabel, useLoad } from '../components';

const PAGE_SIZE = 20;

export function EmployeeListPage() {
  const { user } = useAuth();
  const isAdmin = user?.role === 'ADMIN';
  const [query, setQuery] = useState('');
  const [search, setSearch] = useState('');
  const [page, setPage] = useState(0);
  const { data, error, loading, reload } = useLoad(() => api.listEmployees(search, page, PAGE_SIZE), [search, page]);

  function submit(e: FormEvent) {
    e.preventDefault();
    setPage(0);
    setSearch(query);
  }

  return (
    <section>
      <div className="page-head">
        <h1>Employees</h1>
        {isAdmin && (
          <Link to="/employees/new" className="button primary">
            Add employee
          </Link>
        )}
      </div>
      {!isAdmin && (
        <p className="muted">
          Payroll view: identity numbers are masked and contact details are not shown. Only the Admin can edit records.
        </p>
      )}
      <form onSubmit={submit} className="search" role="search">
        <label htmlFor="q" className="visually-hidden">
          Search by name or employee number
        </label>
        <input id="q" type="search" placeholder="Name or employee number" value={query}
               maxLength={60} onChange={(e) => setQuery(e.target.value)} />
        <button type="submit" className="button">
          Search
        </button>
      </form>

      {loading && <Loading label="Loading employees…" />}
      {!loading && error != null && <ErrorState error={error} onRetry={reload} />}
      {!loading && !error && data && data.items.length === 0 && (
        <Empty>{search ? 'No employees match your search.' : 'There are no employees yet.'}</Empty>
      )}
      {!loading && !error && data && data.items.length > 0 && (
        <>
          <TableRegion><table className="table table--stacked">
            <thead>
              <tr>
                <th>Employee no.</th>
                <th>Name</th>
                <th>Role</th>
                {isAdmin && <th>Login email</th>}
                <th>Joined</th>
                <th>Tax profile</th>
              </tr>
            </thead>
            <tbody>
              {data.items.map((e) => (
                <tr key={e.id}>
                  <td data-label="Employee no.">{e.employeeNo}</td>
                  <td data-label="Name">
                    <Link to={`/employees/${e.id}`}>{e.fullName}</Link>
                  </td>
                  <td data-label="Role">{roleLabel[e.role]}</td>
                  {isAdmin && <td data-label="Login email">{e.loginEmail}</td>}
                  <td data-label="Joined">{e.joinDate}</td>
                  <td data-label="Tax profile">
                    <SupportBadge status={e.payrollSupport} />
                  </td>
                </tr>
              ))}
            </tbody>
          </table></TableRegion>
          <nav className="pager" aria-label="Pagination">
            <button type="button" className="button" disabled={page === 0} onClick={() => setPage(page - 1)}>
              Previous
            </button>
            <span>
              Page {data.page + 1} of {Math.max(data.totalPages, 1)} · {data.totalElements} employees
            </span>
            <button type="button" className="button" disabled={page + 1 >= data.totalPages}
                    onClick={() => setPage(page + 1)}>
              Next
            </button>
          </nav>
        </>
      )}
    </section>
  );
}
