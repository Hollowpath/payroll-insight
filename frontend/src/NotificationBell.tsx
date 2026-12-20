import { useCallback, useEffect, useRef, useState } from 'react';
import { BellIcon } from '@heroicons/react/24/outline';
import { Link, useLocation, useNavigate } from 'react-router-dom';
import { announceOverlay, useCloseOnOtherOverlay } from './overlay';
import { ApiError, api } from './api';
import type { NotificationItem, NotificationList } from './types';

/** Only in-app routes that exist are linked; anything else (for example a screen that is not built yet) is shown as text. */
const LINKABLE = new Set(['/approvals', '/leave', '/overtime', '/substitute-days', '/payroll', '/payslips']);

const s = (params: NotificationItem['params'], key: string) => String(params[key] ?? '');

/** A plain-language line for each event, built only from the safe parameters the server provides. */
export function describe(n: NotificationItem): string {
  const p = n.params;
  switch (n.eventType) {
    case 'LEAVE_SUBMITTED': return `${s(p, 'requesterName') || 'An employee'} submitted a leave request (${s(p, 'startDate')} to ${s(p, 'endDate')}).`;
    case 'LEAVE_CANCELLED': return `${s(p, 'requesterName') || 'An employee'} cancelled a leave request (${s(p, 'startDate')} to ${s(p, 'endDate')}).`;
    case 'LEAVE_APPROVED': return `Your leave request (${s(p, 'startDate')} to ${s(p, 'endDate')}) was approved.`;
    case 'LEAVE_REJECTED': return `Your leave request (${s(p, 'startDate')} to ${s(p, 'endDate')}) was rejected.`;
    case 'OVERTIME_SUBMITTED': return `${s(p, 'requesterName') || 'An employee'} submitted overtime for ${s(p, 'workDate')}.`;
    case 'OVERTIME_APPROVED': return `Your overtime for ${s(p, 'workDate')} was approved.`;
    case 'OVERTIME_REJECTED': return `Your overtime for ${s(p, 'workDate')} was rejected.`;
    case 'SUBSTITUTE_SCHEDULED': return `A substitute day for ${s(p, 'originDate')} was scheduled on ${s(p, 'scheduledDate')}.`;
    case 'PAYROLL_SUBMITTED': return `Payroll for ${s(p, 'wageMonth')} was submitted for your approval.`;
    case 'PAYROLL_SENT_BACK': return `Payroll for ${s(p, 'wageMonth')} was sent back to Draft.`;
    case 'PAYROLL_APPROVED': return `Payroll for ${s(p, 'wageMonth')} was approved.`;
    case 'PAYROLL_REOPENED': return `Payroll for ${s(p, 'wageMonth')} was reopened to Draft.`;
    case 'PAYROLL_PAID': return `Payroll for ${s(p, 'wageMonth')} was recorded as paid.`;
    case 'PAYSLIP_AVAILABLE': return `Your payslip for ${s(p, 'wageMonth')} is available.`;
    default: return 'You have a new notification.';
  }
}

/**
 * The bell: the unread count and, when opened, the signed-in user's own notifications (newest first). Opening a notification
 * marks it read and follows its link when that screen exists; "Mark read" marks it without leaving. A failure to load or to
 * mark is shown, never swallowed, and never blocks the rest of the page.
 */
export function NotificationBell() {
  const [data, setData] = useState<NotificationList | null>(null);
  const [open, setOpen] = useState(false);
  const [failure, setFailure] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [opening, setOpening] = useState<string | null>(null);
  const navigate = useNavigate();
  const root = useRef<HTMLDivElement>(null);
  const button = useRef<HTMLButtonElement>(null);
  const { pathname } = useLocation();
  const close = useCallback(() => setOpen(false), []);
  useEffect(close, [pathname, close]);
  useCloseOnOtherOverlay('notifications', close);
  // A click outside the panel closes it, as does Escape (focus returns to the bell). Opening the navigation sheet closes it too.
  useEffect(() => {
    if (!open) return undefined;
    const outside = (e: MouseEvent) => {
      if (root.current && !root.current.contains(e.target as Node)) setOpen(false);
    };
    document.addEventListener('mousedown', outside);
    return () => document.removeEventListener('mousedown', outside);
  }, [open]);

  const load = useCallback(async () => {
    setLoading(true);
    try {
      setData(await api.notifications());
      setFailure(null);
    } catch (err) {
      setFailure(err instanceof ApiError ? err.message : 'Notifications could not be loaded.');
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void load();
  }, [load]);

  async function markRead(n: NotificationItem): Promise<boolean> {
    if (n.readAt) return true;
    try {
      const updated = await api.markNotificationRead(n.id);
      setData((d) => d && {
        unreadCount: Math.max(0, d.unreadCount - 1),
        notifications: d.notifications.map((x) => (x.id === n.id ? { ...x, readAt: updated.readAt ?? new Date().toISOString() } : x)),
      });
      setFailure(null);
      return true;
    } catch (err) {
      setFailure(err instanceof ApiError ? err.message : 'The notification could not be marked read.');
      return false;
    }
  }

  /**
   * Open: an unread notification is marked read first and the user moves on (and the panel closes) only if that succeeded; on a
   * refusal the user stays where they are with the panel open and the refusal visible. An already-read one moves on at once.
   */
  async function openNotification(n: NotificationItem) {
    if (opening) return;
    setOpening(n.id);
    try {
      if (n.readAt || (await markRead(n))) {
        setOpen(false);
        navigate(n.linkPath);
      }
    } finally {
      setOpening(null);
    }
  }

  const unread = data?.unreadCount ?? 0;
  return (
    <div className="bell" ref={root} onKeyDown={(e) => {
      if (e.key === 'Escape' && open) {
        e.stopPropagation();
        setOpen(false);
        button.current?.focus();
      }
    }}>
      <button type="button" ref={button} className="icon-button" aria-expanded={open} aria-controls="notification-panel"
              aria-label={unread > 0 ? `Notifications, ${unread} unread` : 'Notifications'}
              onClick={() => {
                const next = !open;
                setOpen(next);
                if (next) {
                  announceOverlay('notifications');
                  void load();
                }
              }}>
        <BellIcon className="size-6" aria-hidden="true" />
        {unread > 0 && <span aria-hidden="true" className="icon-badge">{unread}</span>}
      </button>
      {open && (
        <div id="notification-panel" className="panel" role="region" aria-label="Notifications">
          {loading && !data && <p role="status" className="muted">Loading…</p>}
          {failure && <p role="alert" className="field-error">{failure}</p>}
          {data && data.notifications.length === 0 && <p className="muted"><strong>You have no notifications.</strong> New leave, overtime, payroll and payslip events appear here.</p>}
          {data && data.notifications.length > 0 && (
            <ul className="notice-list">
              {data.notifications.map((n) => (
                <li key={n.id} className={n.readAt ? undefined : 'font-bold'}>
                  <span>{describe(n)}</span>
                  <span className="mt-1 block text-sm text-ink2">{new Date(n.createdAt).toLocaleString('en-MY', { dateStyle: 'medium', timeStyle: 'short' })}</span>
                  <span className="mt-2 flex flex-wrap items-center gap-x-3 gap-y-2">
                    {LINKABLE.has(n.linkPath) && (
                      <Link to={n.linkPath} className="link-button" onClick={(e) => { e.preventDefault(); void openNotification(n); }}>Open</Link>
                    )}
                    {!n.readAt && <button type="button" className="link-button" onClick={() => void markRead(n)}>Mark read</button>}
                    {n.readAt && <span className="text-ink2">Read</span>}
                  </span>
                </li>
              ))}
            </ul>
          )}
        </div>
      )}
    </div>
  );
}
