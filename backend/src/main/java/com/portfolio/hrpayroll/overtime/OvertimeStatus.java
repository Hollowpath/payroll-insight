package com.portfolio.hrpayroll.overtime;

public enum OvertimeStatus {
    PENDING,
    APPROVED,
    REJECTED,
    /** Administratively invalidated because the date became a company holiday (D-64); never a rejection. */
    INVALIDATED
}
