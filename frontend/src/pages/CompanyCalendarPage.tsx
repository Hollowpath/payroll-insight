import { useState, type FormEvent } from 'react';
import { ApiError, api } from '../api';
import { Empty, ErrorState, Field, Loading, useLoad } from '../components';
import type { Holiday } from '../types';

/** Admin: company holidays for a year. Edits that would change existing requests are refused by the server. */
export function CompanyCalendarPage() {
  const [year, setYear] = useState(new Date().getFullYear());
  const { data, error, loading, reload } = useLoad(() => api.holidays(year), [year]);
  const [date, setDate] = useState('');
  const [name, setName] = useState('');
  const [fieldErrors, setFieldErrors] = useState<Record<string, string>>({});
  const [message, setMessage] = useState<string | null>(null);
  const [failure, setFailure] = useState<string | null>(null);
  const [editing, setEditing] = useState<Holiday | null>(null);
  const [editDate, setEditDate] = useState('');
  const [editName, setEditName] = useState('');

  async function run(action: () => Promise<unknown>, done: string) {
    setMessage(null);
    setFailure(null);
    setFieldErrors({});
    try {
      await action();
      setMessage(done);
      return true;
    } catch (err) {
      if (err instanceof ApiError) {
        setFieldErrors(err.fieldErrors);
        setFailure(err.message);
      } else setFailure('Something went wrong.');
      return false;
    } finally {
      reload();
    }
  }

  async function add(e: FormEvent) {
    e.preventDefault();
    if (await run(() => api.addHoliday(date, name), 'Holiday added.')) {
      setDate('');
      setName('');
    }
  }

  async function saveEdit(e: FormEvent) {
    e.preventDefault();
    if (!editing) return;
    if (await run(() => api.changeHoliday(editing, editDate, editName), 'Holiday updated.')) setEditing(null);
  }

  return (
    <section>
      <h1>Company holidays</h1>
      <p className="muted">
        Monday–Friday is the fixed working week. Days already counted on pending or approved leave requests are fixed when
        a request is submitted, so a holiday that falls inside one of those requests cannot be added, moved or removed.
      </p>
      <label>
        Year{' '}
        <input type="number" aria-label="Calendar year" value={year} min={2000} max={2100} style={{ width: '6rem' }}
               onChange={(e) => setYear(Number(e.target.value) || year)} />
      </label>
      {message && <p role="status" className="state">{message}</p>}
      {failure && <p role="alert" className="state state-error">{failure}</p>}

      <form className="card" onSubmit={add} noValidate>
        <h2>Add a holiday</h2>
        <Field id="holiday-date" label="Date" error={fieldErrors.date}>
          <input id="holiday-date" type="date" value={date} onChange={(e) => setDate(e.target.value)} />
        </Field>
        <Field id="holiday-name" label="Name" error={fieldErrors.name}>
          <input id="holiday-name" maxLength={100} value={name} onChange={(e) => setName(e.target.value)} />
        </Field>
        <div className="actions">
          <button type="submit" className="button primary" disabled={!date || !name.trim()}>Add holiday</button>
        </div>
      </form>

      {loading && <Loading label="Loading holidays…" />}
      {!loading && error != null && <ErrorState error={error} onRetry={reload} />}
      {!loading && !error && data && data.length === 0 && <Empty>No holidays are configured for {year}.</Empty>}
      {!loading && !error && data && data.length > 0 && (
        <table className="table">
          <thead><tr><th>Date</th><th>Name</th><th /></tr></thead>
          <tbody>
            {data.map((h) =>
              editing?.id === h.id ? (
                <tr key={h.id}>
                  <td colSpan={3}>
                    <form onSubmit={saveEdit} className="search">
                      <input type="date" aria-label="Holiday date" value={editDate} onChange={(e) => setEditDate(e.target.value)} />
                      <input aria-label="Holiday name" maxLength={100} value={editName} onChange={(e) => setEditName(e.target.value)} />
                      <button type="submit" className="button primary">Save</button>
                      <button type="button" className="button" onClick={() => setEditing(null)}>Cancel</button>
                    </form>
                  </td>
                </tr>
              ) : (
                <tr key={h.id}>
                  <td>{h.date}</td>
                  <td>{h.name}</td>
                  <td>
                    <div className="actions">
                      <button type="button" className="button" onClick={() => { setEditing(h); setEditDate(h.date); setEditName(h.name); }}>
                        Edit {h.name}
                      </button>
                      <button type="button" className="button" onClick={() => run(() => api.removeHoliday(h), 'Holiday removed.')}>
                        Remove {h.name}
                      </button>
                    </div>
                  </td>
                </tr>
              ),
            )}
          </tbody>
        </table>
      )}
    </section>
  );
}
