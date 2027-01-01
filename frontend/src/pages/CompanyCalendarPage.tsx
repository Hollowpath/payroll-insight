import { useState, type FormEvent } from 'react';
import { PencilSquareIcon, TrashIcon } from '@heroicons/react/24/outline';
import { ApiError, api } from '../api';
import { useAuth } from '../auth';
import { Dialog, Empty, ErrorState, Field, Loading, TableRegion, useLoad } from '../components';
import type { BindingResult, Holiday, HolidayType, MandatoryKind } from '../types';
import { YearNotice } from './YearNotice';

/** Types an Admin may choose by hand; UNCLASSIFIED is legacy only and STATUTORY_SUBSTITUTE is derived by the system. */
const SELECTABLE: { value: HolidayType; label: string }[] = [
  { value: 'MANDATORY', label: 'Mandatory (one of the five)' },
  { value: 'SELECTED_SIX', label: 'Selected (one of six)' },
  { value: 'ADDITIONAL_FEDERAL', label: 'Additional federal' },
  { value: 'OPTIONAL_COMPANY_PAID', label: 'Optional company-paid' },
];
const KINDS: { value: MandatoryKind; label: string }[] = [
  { value: 'NATIONAL_DAY', label: 'National Day' },
  { value: 'AGONG_BIRTHDAY', label: "Agong's birthday" },
  { value: 'RULER_OR_FT_DAY', label: "Ruler's birthday / Federal Territory Day" },
  { value: 'WORKERS_DAY', label: "Workers' Day" },
  { value: 'MALAYSIA_DAY', label: 'Malaysia Day' },
];
const TYPE_LABEL: Record<HolidayType, string> = {
  UNCLASSIFIED: 'Unclassified',
  MANDATORY: 'Mandatory',
  SELECTED_SIX: 'Selected',
  ADDITIONAL_FEDERAL: 'Additional federal',
  OPTIONAL_COMPANY_PAID: 'Optional company-paid',
  STATUTORY_SUBSTITUTE: 'Statutory replacement day',
};

/**
 * A binding Federal holiday or an optional-event adoption (D-63, D-69). Both change existing records in one step (leave is
 * recounted, substitute entitlements are created, conflicting overtime is invalidated), so the Admin must confirm, and the
 * server's counts of what changed are shown afterwards. The server's refusal (for example a locked payroll month) is shown as given.
 */
function recordedMessage(r: BindingResult) {
  return `Recorded ${r.holiday.name} on ${r.holiday.date}: ${r.leaveRecounted} leave request(s) recounted, ${r.entitlementsCreated} substitute entitlement(s) created, ${r.overtimeInvalidated} overtime entry(ies) invalidated, ${r.substitutesDisplaced} substitute day(s) displaced.`;
}

function ConsequentialHoliday(props: { kind: 'binding' | 'optional'; onDone: () => void; onRecorded: (message: string) => void }) {
  const binding = props.kind === 'binding';
  const [date, setDate] = useState('');
  const [name, setName] = useState('');
  const [confirmed, setConfirmed] = useState(false);
  const [failure, setFailure] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  async function submit(e: FormEvent) {
    e.preventDefault();
    setFailure(null);
    setBusy(true);
    try {
      const r = binding ? await api.recordBindingFederal(date, name.trim(), confirmed) : await api.adoptOptionalHoliday(date, name.trim(), confirmed);
      props.onRecorded(recordedMessage(r));
      setConfirmed(false);
      setDate('');
      setName('');
      props.onDone();
    } catch (err) {
      setFailure(err instanceof ApiError ? err.message : 'Something went wrong.');
    } finally {
      setBusy(false);
    }
  }

  const id = binding ? 'binding' : 'optional';
  return (
    <form onSubmit={submit} noValidate aria-labelledby={`${id}-h`}>
      <h3 id={`${id}-h`} className="visually-hidden">{binding ? 'Record a binding Federal holiday' : 'Adopt an optional State event'}</h3>
      <p className="muted">
        {binding
          ? 'A binding additional Federal holiday can be recorded at any time, even in a Complete year.'
          : 'Adopting an optional State event as a company-paid holiday needs the year to be Draft and every affected payroll month to be open.'}{' '}
        Existing leave on that date is recounted, missing substitute-day entitlements are created and conflicting overtime is
        invalidated, all at once.
      </p>
      <Field id={`${id}-date`} label={binding ? "Binding holiday date" : "Optional holiday date"}><input id={`${id}-date`} type="date" value={date} onChange={(e) => setDate(e.target.value)} /></Field>
      <Field id={`${id}-name`} label={binding ? "Binding holiday name" : "Optional holiday name"}><input id={`${id}-name`} maxLength={100} value={name} onChange={(e) => setName(e.target.value)} /></Field>
      <label>
        <input type="checkbox" checked={confirmed} onChange={(e) => setConfirmed(e.target.checked)} /> I confirm this change to existing leave, substitute days and overtime.
      </label>
      {failure && <p role="alert" className="field-error">{failure}</p>}
      <div className="actions">
        <button type="submit" className="button primary" disabled={busy || !confirmed || !date || !name.trim()}>
          {binding ? 'Record binding holiday' : 'Adopt optional holiday'}
        </button>
      </div>
    </form>
  );
}

/**
 * Admin: company holidays for a year, plus the year's Draft/Complete status. Overtime can be submitted only while the
 * year is Complete; adding, deleting or moving a holiday needs Draft; a name-only correction is always allowed. Edits that
 * would change existing leave or overtime are refused by the server.
 */
export function CompanyCalendarPage() {
  const { user } = useAuth();
  const isAdmin = user?.role === 'ADMIN';
  const [year, setYear] = useState(new Date().getFullYear());
  const { data, error, loading, reload } = useLoad(() => api.holidays(year), [year]);
  const yearStatus = useLoad(() => api.calendarYear(year), [year]);
  const [reopenReason, setReopenReason] = useState('');
  const [noticeConfirmed, setNoticeConfirmed] = useState(false);
  const [reasonError, setReasonError] = useState<string | null>(null);
  const [statusMessage, setStatusMessage] = useState<string | null>(null);
  const [statusFailure, setStatusFailure] = useState<string | null>(null);
  const [statusBusy, setStatusBusy] = useState(false);
  const complete = yearStatus.data?.status === 'COMPLETE';
  // A Complete year is locked against adding, moving and removing ordinary holidays and adopting optional events. A binding Federal holiday and a
  // name-only correction are still allowed. While the status is unknown nothing is disabled here; the server still refuses what it must.
  const locked = complete;

  async function changeStatus(action: () => Promise<unknown>, done: string) {
    setStatusMessage(null);
    setStatusFailure(null);
    setStatusBusy(true);
    try {
      await action();
      setStatusMessage(done);
      setNoticeConfirmed(false);
      setReopenReason('');
      setReasonError(null);
      setReopening(false);
    } catch (err) {
      setStatusFailure(err instanceof ApiError ? err.message : 'Something went wrong.');
    } finally {
      setStatusBusy(false);
      yearStatus.reload();
      reload();
    }
  }

  async function reopen(e: FormEvent) {
    e.preventDefault();
    if (!reopenReason.trim()) {
      setReasonError('A reason is required to reopen a year.');
      return;
    }
    setReasonError(null);
    await changeStatus(() => api.reopenCalendarYear(year, reopenReason.trim()), `The ${year} calendar was reopened.`);
  }
  const [date, setDate] = useState('');
  const [name, setName] = useState('');
  const [type, setType] = useState<HolidayType>('OPTIONAL_COMPANY_PAID');
  const [kind, setKind] = useState<MandatoryKind>('NATIONAL_DAY');
  const [classifyType, setClassifyType] = useState<HolidayType>('OPTIONAL_COMPANY_PAID');
  const [classifyKind, setClassifyKind] = useState<MandatoryKind>('NATIONAL_DAY');
  const [fieldErrors, setFieldErrors] = useState<Record<string, string>>({});
  const [message, setMessage] = useState<string | null>(null);
  const [failure, setFailure] = useState<string | null>(null);
  const [editing, setEditing] = useState<Holiday | null>(null);
  const [addOpen, setAddOpen] = useState(false);
  const [addKind, setAddKind] = useState<'holiday' | 'binding' | 'optional'>('holiday');
  const [removing, setRemoving] = useState<Holiday | null>(null);
  const [reopening, setReopening] = useState(false);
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
      yearStatus.reload();        // the year's unclassified count and completion blockers depend on the holiday list
    }
  }

  async function add(e: FormEvent) {
    e.preventDefault();
    if (await run(() => api.addHoliday(date, name, type, type === 'MANDATORY' ? kind : null), 'Holiday added.')) {
      setDate('');
      setName('');
      setAddOpen(false);
    }
  }

  async function saveEdit(e: FormEvent) {
    e.preventDefault();
    if (!editing) return;
    if (await run(() => api.changeHoliday(editing, editDate, editName), 'Holiday updated.')) setEditing(null);
  }

  const openAdd = () => {
    setFailure(null);
    setFieldErrors({});
    setAddKind(locked ? 'binding' : 'holiday');
    setAddOpen(true);
  };
  const closeAdd = () => setAddOpen(false);

  return (
    <section>
      <div className="page-head">
        <h1>Company holidays</h1>
        {isAdmin && <button type="button" className="button primary" onClick={openAdd}>Add holiday</button>}
      </div>
      <p className="muted">
        Monday–Friday is the fixed working week. Days already counted on pending or approved leave requests are fixed when
        a request is submitted, so a holiday that falls inside one of those requests cannot be added, moved or removed.
      </p>
      <label>
        Year{' '}
        <input type="number" aria-label="Calendar year" value={year} min={2000} max={2100} style={{ width: '6rem' }}
               onChange={(e) => setYear(Number(e.target.value) || year)} />
      </label>

      <YearNotice year={year} onChange={setYear} />
      <section className="card" aria-labelledby="year-status-h">
        <h2 id="year-status-h">{year} calendar status</h2>
        {yearStatus.loading && <p className="muted">Loading status…</p>}
        {!yearStatus.loading && yearStatus.error != null && <p className="muted">The calendar status could not be loaded.</p>}
        {!yearStatus.loading && !yearStatus.error && yearStatus.data && (
          <>
            <p>
              <span className={`badge ${complete ? 'badge-supported' : 'badge-incomplete'}`}>{complete ? 'Complete' : 'Draft'}</span>{' '}
              {complete && yearStatus.data.completedByName && (
                <span className="muted">
                  marked Complete by {yearStatus.data.completedByName}
                  {yearStatus.data.completedAt ? ` on ${new Date(yearStatus.data.completedAt).toLocaleDateString('en-MY', { timeZone: 'Asia/Kuala_Lumpur', dateStyle: 'medium' })}` : ''}
                </span>
              )}
            </p>
            <p className="muted">
              Employees can submit overtime for a year only while it is <strong>Complete</strong>. Adding, deleting or moving
              a holiday needs the year to be <strong>Draft</strong>; renaming a holiday is always allowed. Reopening does not
              change overtime that was already submitted, but it blocks new submissions and approvals until the year is
              Complete again.
            </p>
            {complete && yearStatus.data.legacyComplete && (
              <p role="status" className="state state-error">
                This year was marked Complete before holidays were classified, so overtime submission and approval stay
                blocked. Reopen it, classify every holiday and mark it Complete again.
              </p>
            )}
            {!complete && yearStatus.data.unclassifiedCount > 0 && (
              <p className="muted">{yearStatus.data.unclassifiedCount} unclassified holiday(s) need a type before this year can be Complete.</p>
            )}
            {!complete && yearStatus.data.completionBlockers.length > 0 && (
              <>
                <p>Not ready to be marked Complete:</p>
                <ul aria-label="Completion blockers">
                  {yearStatus.data.completionBlockers.map((b) => <li key={b}>{b}</li>)}
                </ul>
              </>
            )}
            {complete && yearStatus.data.jurisdiction && (
              <p className="muted">
                Completed for {yearStatus.data.jurisdiction.replace(/_/g, ' ')}; the annual public-holiday notice was confirmed
                {yearStatus.data.noticeDeclaredAt ? ` on ${new Date(yearStatus.data.noticeDeclaredAt).toLocaleDateString('en-MY', { timeZone: 'Asia/Kuala_Lumpur', dateStyle: 'medium' })}` : ''}.
              </p>
            )}
            {isAdmin && !complete && (
              <>
                <label className="check">
                  <input type="checkbox" checked={noticeConfirmed} onChange={(e) => setNoticeConfirmed(e.target.checked)} />{' '}
                  I confirm the annual public-holiday notice for {year} has been reviewed against this calendar.
                </label>
                <div className="actions">
                  <button type="button" className="button primary" disabled={statusBusy || !noticeConfirmed}
                          onClick={() => changeStatus(() => api.completeCalendarYear(year, noticeConfirmed), `The ${year} calendar was marked Complete.`)}>
                    Mark {year} Complete
                  </button>
                </div>
                {!noticeConfirmed && <p className="disabled-reason">Confirm the notice review to mark the year Complete.</p>}
              </>
            )}
            {isAdmin && complete && !reopening && (
              <div className="actions">
                <button type="button" className="button" onClick={() => setReopening(true)}>Reopen {year}</button>
              </div>
            )}
            {isAdmin && complete && reopening && (
              <form onSubmit={reopen} noValidate>
                <Field id="reopen-reason" label="Reason for reopening" error={reasonError ?? undefined}>
                  <input id="reopen-reason" maxLength={500} value={reopenReason} autoFocus
                         onChange={(e) => setReopenReason(e.target.value)} />
                </Field>
                <div className="actions">
                  <button type="submit" className="button danger" disabled={statusBusy}>Confirm reopening {year}</button>
                  <button type="button" className="button" onClick={() => { setReopening(false); setReasonError(null); setReopenReason(''); }}>Cancel</button>
                </div>
              </form>
            )}
          </>
        )}
        {statusMessage && <p role="status" className="state">{statusMessage}</p>}
        {statusFailure && <p role="alert" className="state state-error">{statusFailure}</p>}
      </section>
      {message && <p role="status" className="state">{message}</p>}
      {failure && !addOpen && !removing && <p role="alert" className="state state-error">{failure}</p>}

      {locked && isAdmin && (
        <p id="calendar-locked-note" className="state">
          {year} is Complete, so holidays cannot be removed or moved, and ordinary holidays and optional events cannot be added. A holiday can still be renamed, and a
          binding Federal holiday can still be recorded. Reopen {year} to change anything else.
        </p>
      )}

      {loading && <Loading label="Loading holidays…" />}
      {!loading && error != null && <ErrorState error={error} onRetry={reload} />}
      {!loading && !error && data && data.length === 0 && (
        <Empty>
          <strong>No holidays are configured for {year}.</strong>
          {isAdmin ? 'Use Add holiday to record the first one.' : 'An Administrator adds the company holidays.'}
        </Empty>
      )}
      {!loading && !error && data && data.length > 0 && (
        <>
        <h2 id="holiday-list-h">Holidays in {year} <span className="badge badge-count" aria-label={`${data.length} ${data.length === 1 ? 'holiday' : 'holidays'}`}>{data.length}</span></h2>
        <TableRegion><table className="table table--stacked" aria-labelledby="holiday-list-h">
          <thead><tr><th>Date</th><th>Name</th><th>Type</th><th><span className="visually-hidden">Actions</span></th></tr></thead>
          <tbody>
            {data.map((h) =>
              editing?.id === h.id ? (
                <tr key={h.id} className="slot">
                  <td colSpan={4}>
                    <form onSubmit={saveEdit} className="search">
                      <input type="date" aria-label="Holiday date" value={editDate} disabled={locked} aria-describedby={locked ? 'calendar-locked-note' : undefined} onChange={(e) => setEditDate(e.target.value)} />
                      <input aria-label="Holiday name" maxLength={100} value={editName} onChange={(e) => setEditName(e.target.value)} />
                      <button type="submit" className="button primary">Save</button>
                      <button type="button" className="button" onClick={() => setEditing(null)}>Cancel</button>
                    </form>
                  </td>
                </tr>
              ) : (
                <tr key={h.id}>
                  <td data-label="Date" className="nowrap">{h.date}</td>
                  <td data-label="Name">{h.name}</td>
                  <td data-label="Type">
                    {TYPE_LABEL[h.type]}
                    {h.type === 'MANDATORY' && h.mandatoryKind ? ` · ${KINDS.find((k) => k.value === h.mandatoryKind)?.label ?? ''}` : ''}
                    {h.type === 'STATUTORY_SUBSTITUTE' && (
                      <span className="muted"> (automatic, {h.replacementReason === 'OVERLAP' ? 'overlapping holiday' : 'Sunday rest day'})</span>
                    )}
                  </td>
                  <td>
                    {h.type === 'STATUTORY_SUBSTITUTE' ? (
                      <span className="muted">Managed automatically</span>
                    ) : (
                      <div className="actions row-actions">
                        {h.type === 'UNCLASSIFIED' && isAdmin && (
                          <>
                            <select aria-label={`Type for ${h.name}`} value={classifyType}
                                    onChange={(e) => setClassifyType(e.target.value as HolidayType)}>
                              {SELECTABLE.map((o) => <option key={o.value} value={o.value}>{o.label}</option>)}
                            </select>
                            {classifyType === 'MANDATORY' && (
                              <select aria-label={`Category for ${h.name}`} value={classifyKind}
                                      onChange={(e) => setClassifyKind(e.target.value as MandatoryKind)}>
                                {KINDS.map((o) => <option key={o.value} value={o.value}>{o.label}</option>)}
                              </select>
                            )}
                            <button type="button" className="button" aria-label={`Classify ${h.name}`}
                                    onClick={() => run(() => api.classifyHoliday(h, classifyType, classifyType === 'MANDATORY' ? classifyKind : null), 'Holiday classified.').then(() => yearStatus.reload())}>
                              Classify
                            </button>
                          </>
                        )}
                        <button type="button" className="button" aria-label={`Edit ${h.name}`} onClick={() => { setEditing(h); setEditDate(h.date); setEditName(h.name); }}>
                          <PencilSquareIcon className="size-5" aria-hidden="true" /> Edit
                        </button>
                        <button type="button" className="button danger" aria-label={`Remove ${h.name}`} disabled={locked} aria-describedby={locked ? 'calendar-locked-note' : undefined} onClick={() => { setFailure(null); setRemoving(h); }}>
                          <TrashIcon className="size-5" aria-hidden="true" /> Remove
                        </button>
                      </div>
                    )}
                  </td>
                </tr>
              ),
            )}
          </tbody>
        </table></TableRegion>
        </>
      )}

      {addOpen && isAdmin && (
        <Dialog title="Add a holiday" onClose={closeAdd}>
          <fieldset className="segmented-fieldset">
            <legend>What are you adding?</legend>
            {([['holiday', 'Company holiday'], ['binding', 'Binding Federal holiday'], ['optional', 'Optional State event']] as const).map(([v, label]) => (
              <label key={v}><input type="radio" name="add-kind" checked={addKind === v} disabled={locked && v !== 'binding'} aria-describedby={locked && v !== 'binding' ? 'add-locked-note' : undefined} onChange={() => setAddKind(v)} /> {label}</label>
            ))}
          </fieldset>
          {locked && <p id="add-locked-note" className="muted">{year} is Complete, so only a binding Federal holiday can be recorded. Reopen {year} to add a company holiday or adopt an optional State event.</p>}
          {addKind === 'holiday' && (
            <form onSubmit={add} noValidate>
              <Field id="holiday-date" label="Date" error={fieldErrors.date}>
                <input id="holiday-date" type="date" value={date} onChange={(e) => setDate(e.target.value)} />
              </Field>
              <Field id="holiday-name" label="Name" error={fieldErrors.name}>
                <input id="holiday-name" maxLength={100} value={name} onChange={(e) => setName(e.target.value)} />
              </Field>
              <Field id="holiday-type" label="Type" error={fieldErrors.type}>
                <select id="holiday-type" value={type} onChange={(e) => setType(e.target.value as HolidayType)}>
                  {SELECTABLE.map((o) => <option key={o.value} value={o.value}>{o.label}</option>)}
                </select>
              </Field>
              {type === 'MANDATORY' && (
                <Field id="holiday-kind" label="Mandatory category" error={fieldErrors.mandatoryKind}>
                  <select id="holiday-kind" value={kind} onChange={(e) => setKind(e.target.value as MandatoryKind)}>
                    {KINDS.map((o) => <option key={o.value} value={o.value}>{o.label}</option>)}
                  </select>
                </Field>
              )}
              {failure && <p role="alert" className="state state-error">{failure}</p>}
              <div className="actions">
                <button type="button" className="button" onClick={closeAdd}>Cancel</button>
                <button type="submit" className="button primary" disabled={!date || !name.trim()}>Add holiday</button>
              </div>
            </form>
          )}
          {addKind !== 'holiday' && (
            <ConsequentialHoliday
              key={addKind}
              kind={addKind}
              onDone={() => { reload(); yearStatus.reload(); }}
              onRecorded={(m) => { setMessage(m); setAddOpen(false); }}
            />
          )}
        </Dialog>
      )}

      {removing && (
        <Dialog title={`Remove ${removing.name}?`} role="alertdialog" describedBy="remove-desc" onClose={() => setRemoving(null)}>
          <p id="remove-desc">
            {removing.name} on {removing.date} will be removed from the {year} calendar. This is refused when the day falls inside pending or
            approved leave, or when the year is Complete.
          </p>
          {failure && <p role="alert" className="state state-error">{failure}</p>}
          <div className="actions">
            <button type="button" className="button" onClick={() => setRemoving(null)}>Cancel</button>
            <button type="button" className="button danger" onClick={async () => { if (await run(() => api.removeHoliday(removing), 'Holiday removed.')) setRemoving(null); }}>
              Remove holiday
            </button>
          </div>
        </Dialog>
      )}
    </section>
  );
}
