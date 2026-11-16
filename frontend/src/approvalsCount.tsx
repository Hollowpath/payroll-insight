import { createContext, useCallback, useContext, useEffect, useMemo, useState, type ReactNode } from 'react';
import { api } from './api';
import { useAuth } from './auth';

interface CountState {
  /** Leave and overtime pending counts, kept apart; total is their sum, for the navigation badge. */
  count: number | null;
  overtimeCount: number | null;
  total: number | null;
  refresh: () => void;
}

const Ctx = createContext<CountState>({ count: null, overtimeCount: null, total: null, refresh: () => {} });

/** Keeps the navigation's pending-approvals count in step with the inbox (Officer/Admin only). */
export function ApprovalsCountProvider({ children }: { children: ReactNode }) {
  const { user } = useAuth();
  const isApprover = user?.role === 'ADMIN' || user?.role === 'PAYROLL_OFFICER';
  const [counts, setCounts] = useState<{ leave: number; overtime: number } | null>(null);
  const [tick, setTick] = useState(0);
  const refresh = useCallback(() => setTick((t) => t + 1), []);

  useEffect(() => {
    if (!isApprover) {
      setCounts(null);
      return;
    }
    let cancelled = false;
    api
      .approvals('PENDING')
      .then((r) => !cancelled && setCounts({ leave: r.pendingCount, overtime: r.overtimePendingCount ?? 0 }))
      .catch(() => !cancelled && setCounts(null));
    return () => {
      cancelled = true;
    };
  }, [isApprover, tick]);

  const value = useMemo(
    () => ({
      count: counts?.leave ?? null,
      overtimeCount: counts?.overtime ?? null,
      total: counts ? counts.leave + counts.overtime : null,
      refresh,
    }),
    [counts, refresh],
  );
  return <Ctx.Provider value={value}>{children}</Ctx.Provider>;
}

export const useApprovalsCount = () => useContext(Ctx);
