import { createContext, useCallback, useContext, useEffect, useMemo, useState, type ReactNode } from 'react';
import { api } from './api';
import { useAuth } from './auth';

interface CountState {
  count: number | null;
  refresh: () => void;
}

const Ctx = createContext<CountState>({ count: null, refresh: () => {} });

/** Keeps the navigation's pending-approvals count in step with the inbox (Officer/Admin only). */
export function ApprovalsCountProvider({ children }: { children: ReactNode }) {
  const { user } = useAuth();
  const isApprover = user?.role === 'ADMIN' || user?.role === 'PAYROLL_OFFICER';
  const [count, setCount] = useState<number | null>(null);
  const [tick, setTick] = useState(0);
  const refresh = useCallback(() => setTick((t) => t + 1), []);

  useEffect(() => {
    if (!isApprover) {
      setCount(null);
      return;
    }
    let cancelled = false;
    api
      .approvals('PENDING')
      .then((r) => !cancelled && setCount(r.pendingCount))
      .catch(() => !cancelled && setCount(null));
    return () => {
      cancelled = true;
    };
  }, [isApprover, tick]);

  const value = useMemo(() => ({ count, refresh }), [count, refresh]);
  return <Ctx.Provider value={value}>{children}</Ctx.Provider>;
}

export const useApprovalsCount = () => useContext(Ctx);
